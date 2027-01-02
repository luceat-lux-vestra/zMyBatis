package com.algorist.zMyBatis.sandbox;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.ibatis.builder.ParameterMappingTokenHandler;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.parsing.GenericTokenParser;
import org.apache.ibatis.parsing.TokenHandler;
import org.apache.ibatis.parsing.XNode;
import org.apache.ibatis.reflection.ParamNameResolver;
import org.apache.ibatis.scripting.xmltags.DynamicContext;
import org.apache.ibatis.scripting.xmltags.ForEachSqlNode;
import org.apache.ibatis.scripting.xmltags.MixedSqlNode;
import org.apache.ibatis.scripting.xmltags.OgnlCache;
import org.apache.ibatis.scripting.xmltags.SqlNode;
import org.apache.ibatis.scripting.xmltags.StaticTextSqlNode;
import org.apache.ibatis.scripting.xmltags.TextSqlNode;
import org.apache.ibatis.scripting.xmltags.TrimSqlNode;
import org.apache.ibatis.scripting.xmltags.VarDeclSqlNode;
import org.apache.ibatis.scripting.xmltags.XMLScriptBuilder;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.type.SimpleTypeRegistry;

/**
 * Stock {@link XMLScriptBuilder} subclass that wraps every {@link StaticTextSqlNode} and
 * {@link TextSqlNode} produced at any nesting depth (including inside {@code <if>},
 * {@code <choose>}, {@code <trim>}, {@code <where>}, {@code <set>}, and {@code <foreach>}) so
 * every {@code #{...}} placeholder emits a dynamically allocated PUA sentinel and every
 * runtime-evaluated {@code ${...}} expression is recorded together with active {@code <bind>}/
 * {@code <foreach>} lexical scope origins.
 */
final class SlotTrackingXmlScriptBuilder extends XMLScriptBuilder {
    private static final Field MIXED_CONTENTS_FIELD = declaredField(MixedSqlNode.class, "contents");
    private static final Field STATIC_TEXT_FIELD = declaredField(StaticTextSqlNode.class, "text");
    private static final Field DYNAMIC_TEXT_FIELD = declaredField(TextSqlNode.class, "text");
    private static final Field VAR_DECL_NAME_FIELD = declaredField(VarDeclSqlNode.class, "name");
    private static final Field VAR_DECL_EXPR_FIELD = declaredField(VarDeclSqlNode.class, "expression");
    private static final Field FOREACH_COLLECTION_FIELD =
        declaredField(ForEachSqlNode.class, "collectionExpression");
    private static final Field FOREACH_NULLABLE_FIELD = declaredField(ForEachSqlNode.class, "nullable");
    private static final Field FOREACH_CONTENTS_FIELD = declaredField(ForEachSqlNode.class, "contents");
    private static final Field FOREACH_OPEN_FIELD = declaredField(ForEachSqlNode.class, "open");
    private static final Field FOREACH_CLOSE_FIELD = declaredField(ForEachSqlNode.class, "close");
    private static final Field FOREACH_SEPARATOR_FIELD = declaredField(ForEachSqlNode.class, "separator");
    private static final Field FOREACH_ITEM_FIELD = declaredField(ForEachSqlNode.class, "item");
    private static final Field FOREACH_INDEX_FIELD = declaredField(ForEachSqlNode.class, "index");
    private static final Field CONTEXT_PARAM_OBJECT_FIELD = declaredField(DynamicContext.class, "parameterObject");
    private static final Field CONTEXT_PARAM_TYPE_FIELD = declaredField(DynamicContext.class, "parameterType");
    private static final Field CONTEXT_PARAM_NAME_RESOLVER_FIELD =
        declaredField(DynamicContext.class, "paramNameResolver");
    private static final Field CONTEXT_PARAM_EXISTS_FIELD = declaredField(DynamicContext.class, "paramExists");

    private final SlotTrackingSession.SlotTracker tracker;

    SlotTrackingXmlScriptBuilder(
            Configuration configuration,
            XNode context,
            Class<?> parameterType,
            ParamNameResolver paramNameResolver,
            SlotTrackingSession.SlotTracker tracker) {
        super(configuration, context, parameterType, paramNameResolver);
        this.tracker = tracker;
    }

    static final class TrimOverrideUnsupportedException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    @Override
    protected MixedSqlNode parseDynamicTags(XNode node) {
        MixedSqlNode mixed = super.parseDynamicTags(node);
        // Stock trim compares the rendered SQL with '?' markers. A sentinel can change
        // which override matches. Refuse only when execution enters the affected trim.
        if ("trim".equals(node.getName())
                && (node.getStringAttribute("prefixOverrides", "").contains("?")
                    || node.getStringAttribute("suffixOverrides", "").contains("?"))) {
            return new MixedSqlNode(List.of(context -> {
                throw new TrimOverrideUnsupportedException();
            }));
        }
        List<SqlNode> original = readMixedContents(mixed);
        List<SqlNode> wrapped = new ArrayList<>(original.size());
        for (SqlNode child : original) {
            if (child instanceof StaticTextSqlNode staticNode) {
                String text = readStaticText(staticNode);
                wrapped.add(new SlotTrackingStaticTextSqlNode(configuration, text, tracker));
            } else if (child instanceof TextSqlNode textNode) {
                String text = readDynamicText(textNode);
                wrapped.add(new SlotTrackingTextSqlNode(configuration, text, tracker));
            } else if (child instanceof VarDeclSqlNode varNode) {
                String name = (String) readField(VAR_DECL_NAME_FIELD, varNode);
                String expression = (String) readField(VAR_DECL_EXPR_FIELD, varNode);
                wrapped.add(new SlotTrackingVarDeclSqlNode(varNode, name, expression, tracker));
            } else if (child instanceof ForEachSqlNode forEachNode) {
                wrapped.add(new SlotTrackingForEachSqlNode(configuration, forEachNode, tracker));
            } else if (child instanceof TrimSqlNode trimNode) {
                wrapped.add(new SlotTrackingScopedSqlNode(trimNode, tracker));
            } else {
                wrapped.add(child);
            }
        }
        return new MixedSqlNode(wrapped);
    }

    static String parseParamWithSlots(
            Configuration configuration,
            DynamicContext context,
            String text,
            SlotTrackingSession.SlotTracker tracker) {
        tracker.checkForSentinelCollision(text);
        List<ParameterMapping> mappings = context.getParameterMappings();
        ParameterMappingTokenHandler delegate = new ParameterMappingTokenHandler(
            mappings,
            configuration,
            readField(CONTEXT_PARAM_OBJECT_FIELD, context),
            (Class<?>) readField(CONTEXT_PARAM_TYPE_FIELD, context),
            context.getBindings(),
            (ParamNameResolver) readField(CONTEXT_PARAM_NAME_RESOLVER_FIELD, context),
            (Boolean) readField(CONTEXT_PARAM_EXISTS_FIELD, context)
        );
        TokenHandler slotHandler = content -> {
            String replacement = delegate.handleToken(content);
            if (!"?".equals(replacement)) {
                throw new IllegalStateException("mybatis-slot-tracking-unexpected-token-replacement");
            }
            ParameterMapping mapping = mappings.get(mappings.size() - 1);
            if (mapping.hasValue()) {
                if (mapping.getValue() == null) {
                    tracker.recordNullMapping(mapping.getProperty());
                }
                tracker.recordForeachMapping(mapping.getProperty());
            }
            return tracker.allocateSentinel();
        };
        return new GenericTokenParser("#{", "}", slotHandler).parse(text);
    }

    static final class SlotTrackingStaticTextSqlNode implements SqlNode {
        private final Configuration configuration;
        private final String text;
        private final SlotTrackingSession.SlotTracker tracker;

        SlotTrackingStaticTextSqlNode(
                Configuration configuration,
                String text,
                SlotTrackingSession.SlotTracker tracker) {
            this.configuration = configuration;
            this.text = text;
            this.tracker = tracker;
        }

        @Override
        public boolean apply(DynamicContext context) {
            context.appendSql(parseParamWithSlots(configuration, context, text, tracker));
            return true;
        }
    }

    static final class SlotTrackingTextSqlNode implements SqlNode {
        private final Configuration configuration;
        private final String text;
        private final SlotTrackingSession.SlotTracker tracker;

        SlotTrackingTextSqlNode(
                Configuration configuration,
                String text,
                SlotTrackingSession.SlotTracker tracker) {
            this.configuration = configuration;
            this.text = text;
            this.tracker = tracker;
        }

        @Override
        public boolean apply(DynamicContext context) {
            GenericTokenParser rawParser = new GenericTokenParser(
                "${",
                "}",
                new RecordingBindingTokenParser(context, tracker)
            );
            String afterRaw = rawParser.parse(text);
            context.appendSql(parseParamWithSlots(configuration, context, afterRaw, tracker));
            return true;
        }
    }

    private static final class SlotTrackingVarDeclSqlNode implements SqlNode {
        private final VarDeclSqlNode delegate;
        private final String name;
        private final String expression;
        private final SlotTrackingSession.SlotTracker tracker;

        SlotTrackingVarDeclSqlNode(
                VarDeclSqlNode delegate,
                String name,
                String expression,
                SlotTrackingSession.SlotTracker tracker) {
            this.delegate = delegate;
            this.name = name;
            this.expression = expression;
            this.tracker = tracker;
        }

        @Override
        public boolean apply(DynamicContext context) {
            boolean applied = delegate.apply(context);
            tracker.recordBind(name, expression);
            return applied;
        }
    }

    /**
     * Wraps a {@link ForEachSqlNode}'s body so every iteration gets its own lexical local-origin
     * scope matching MyBatis's per-iteration {@code PrefixedContext} copy of {@code bindings}.
     * Resets {@code index}, {@code item}, and any body {@code <bind>} declarations on each
     * iteration so an earlier iteration's constant bind cannot mask a later iteration's item or
     * accumulate quadratically across iterations.
     */
    private static final class SlotTrackingForEachSqlNode implements SqlNode {
        private static final String SYNTHETIC_COLLECTION_KEY = "__zmybatis_foreach_collection__";

        private final Configuration configuration;
        private final SqlNode contents;
        private final String collectionExpression;
        private final Boolean nullable;
        private final String index;
        private final String item;
        private final String open;
        private final String close;
        private final String separator;
        private final SlotTrackingSession.SlotTracker tracker;

        SlotTrackingForEachSqlNode(
                Configuration configuration,
                ForEachSqlNode template,
                SlotTrackingSession.SlotTracker tracker) {
            this.configuration = configuration;
            this.contents = (SqlNode) readField(FOREACH_CONTENTS_FIELD, template);
            this.collectionExpression = (String) readField(FOREACH_COLLECTION_FIELD, template);
            this.nullable = (Boolean) readField(FOREACH_NULLABLE_FIELD, template);
            this.index = (String) readField(FOREACH_INDEX_FIELD, template);
            this.item = (String) readField(FOREACH_ITEM_FIELD, template);
            this.open = (String) readField(FOREACH_OPEN_FIELD, template);
            this.close = (String) readField(FOREACH_CLOSE_FIELD, template);
            this.separator = (String) readField(FOREACH_SEPARATOR_FIELD, template);
            this.tracker = tracker;
        }

        @Override
        public boolean apply(DynamicContext context) {
            Map<String, Object> bindings = context.getBindings();
            Object collectionValue = OgnlCache.getValue(collectionExpression, bindings);
            if (collectionValue instanceof SandboxDtoMap) {
                throw new SandboxDtoMap.DtoForEachIterationUnsupportedException();
            }
            // MyBatis binds the item last, so only a distinct index remains visible to the body.
            String trackedIndex = index != null && !index.isEmpty() && !index.equals(item) ? index : null;
            // Observe only the delegate's private binding. The mapper still sees its original collection.
            Object delegateCollection = trackedIndex != null && collectionValue instanceof Iterable<?> values
                ? new IndexTrackingIterable(values)
                : collectionValue;
            String syntheticKey = allocateUniqueSyntheticKey(bindings);
            bindings.put(syntheticKey, delegateCollection);
            try {
                // MyBatis copies outer bindings into each PrefixedContext. The delegate
                // has already evaluated the collection when it invokes the body.
                SqlNode body = iteration -> {
                    iteration.getBindings().remove(syntheticKey);
                    return contents.apply(iteration);
                };
                ForEachSqlNode delegate = new ForEachSqlNode(
                    configuration,
                    new SlotTrackingForEachIterationNode(
                        body, collectionExpression, item, trackedIndex, tracker, delegateCollection
                    ),
                    syntheticKey,
                    nullable,
                    index,
                    item,
                    open,
                    close,
                    separator
                );
                return delegate.apply(context);
            } finally {
                if (bindings.get(syntheticKey) == delegateCollection) {
                    bindings.remove(syntheticKey);
                }
            }
        }

        private String allocateUniqueSyntheticKey(Map<String, Object> bindings) {
            if (!isKeyInUse(bindings, SYNTHETIC_COLLECTION_KEY)) {
                return SYNTHETIC_COLLECTION_KEY;
            }
            int suffix = 1;
            while (isKeyInUse(bindings, SYNTHETIC_COLLECTION_KEY + suffix)) {
                suffix++;
            }
            return SYNTHETIC_COLLECTION_KEY + suffix;
        }

        private boolean isKeyInUse(Map<String, Object> bindings, String candidate) {
            if (candidate.equals(item) || candidate.equals(index) || bindings.containsKey(candidate)) {
                return true;
            }
            Object parameter = bindings.get(DynamicContext.PARAMETER_OBJECT_KEY);
            return parameter instanceof Map<?, ?> parameterMap && parameterMap.containsKey(candidate);
        }
    }

    // ForEachSqlNode inspects each element immediately before applying its body. Observe
    // that same element, including Map.Entry values whose key happens to equal the ordinal.
    private static final class IndexTrackingIterable implements Iterable<Object> {
        private final Iterable<?> source;
        private boolean positional;

        IndexTrackingIterable(Iterable<?> source) {
            this.source = source;
        }

        @Override
        public Iterator<Object> iterator() {
            Iterator<?> delegate = source.iterator();
            return new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return delegate.hasNext();
                }

                @Override
                public Object next() {
                    Object element = delegate.next();
                    positional = !(element instanceof Map.Entry<?, ?>);
                    return element;
                }
            };
        }
    }

    private static final class SlotTrackingForEachIterationNode implements SqlNode {
        private final SqlNode contents;
        private final String collectionExpression;
        private final String item;
        private final String index;
        private final SlotTrackingSession.SlotTracker tracker;
        private final Object collection;
        private int position;

        SlotTrackingForEachIterationNode(
                SqlNode contents,
                String collectionExpression,
                String item,
                String index,
                SlotTrackingSession.SlotTracker tracker,
                Object collection) {
            this.contents = contents;
            this.collectionExpression = collectionExpression;
            this.item = item;
            this.index = index;
            this.tracker = tracker;
            this.collection = collection;
        }

        private String indexOrigin(int ordinal) {
            if (collection instanceof IndexTrackingIterable observed && observed.positional) {
                return Integer.toString(ordinal);
            }
            if (collection.getClass().isArray() && !(Array.get(collection, ordinal) instanceof Map.Entry<?, ?>)) {
                return Integer.toString(ordinal);
            }
            return collectionExpression;
        }

        @Override
        public boolean apply(DynamicContext context) {
            tracker.pushScope();
            try {
                // The collection was evaluated outside this iteration. Origins are resolved
                // backwards, so record the item before a generated index can shadow its root.
                tracker.recordForeachLocal(item, "FOREACH_ITEM", collectionExpression);
                if (index != null) {
                    tracker.recordForeachLocal(index, "FOREACH_INDEX", indexOrigin(position));
                    position++;
                }
                return contents.apply(context);
            } finally {
                tracker.popScope();
            }
        }
    }

    private static final class SlotTrackingScopedSqlNode implements SqlNode {
        private final SqlNode delegate;
        private final SlotTrackingSession.SlotTracker tracker;

        SlotTrackingScopedSqlNode(
                SqlNode delegate,
                SlotTrackingSession.SlotTracker tracker) {
            this.delegate = delegate;
            this.tracker = tracker;
        }

        @Override
        public boolean apply(DynamicContext context) {
            tracker.pushScope();
            try {
                return delegate.apply(context);
            } finally {
                tracker.popScope();
            }
        }
    }

    /**
     * Exact counterpart of stock {@code TextSqlNode$BindingTokenParser} that records every
     * runtime-evaluated {@code ${...}} expression (including parameterless expressions and
     * expressions nested inside {@code #{...}}) and guards against sentinel collisions in rendered
     * output.
     */
    private static final class RecordingBindingTokenParser implements TokenHandler {
        private final DynamicContext context;
        private final SlotTrackingSession.SlotTracker tracker;

        RecordingBindingTokenParser(
                DynamicContext context,
                SlotTrackingSession.SlotTracker tracker) {
            this.context = context;
            this.tracker = tracker;
        }

        @Override
        public String handleToken(String content) {
            Object parameter = context.getBindings().get(DynamicContext.PARAMETER_OBJECT_KEY);
            if (parameter == null) {
                context.getBindings().put("value", null);
                tracker.recordLocal("value", DynamicContext.PARAMETER_OBJECT_KEY);
            } else if (SimpleTypeRegistry.isSimpleType(parameter.getClass())) {
                context.getBindings().put("value", parameter);
                tracker.recordLocal("value", DynamicContext.PARAMETER_OBJECT_KEY);
            }
            tracker.recordRawExpression(content);
            SlotTrackingSession.enterDtoToStringDeny();
            try {
                Object value = OgnlCache.getValue(content, context.getBindings());
                if (containsSandboxDtoMap(value, tracker)) {
                    throw new SandboxDtoMap.DtoRawInterpolationUnsupportedException();
                }
                String rendered = value == null ? "" : String.valueOf(value);
                tracker.checkForSentinelCollision(rendered);
                return rendered;
            } finally {
                SlotTrackingSession.exitDtoToStringDeny();
            }
        }
    }

    static boolean containsSandboxDtoMap(
            Object root,
            SlotTrackingSession.SlotTracker tracker) {
        if (root == null) {
            return false;
        }
        if (root instanceof SandboxDtoMap) {
            return true;
        }
        if (!isCompositeContainer(root) || tracker.isKnownDtoFree(root)) {
            return false;
        }
        tracker.recordDtoContainerWalk();
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Object> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            Object current = stack.pop();
            if (current == null || tracker.isKnownDtoFree(current) || !visited.add(current)) {
                continue;
            }
            if (current instanceof SandboxDtoMap) {
                return true;
            }
            enqueueDtoCandidates(stack, current);
        }
        markVisitedDtoFree(visited, tracker);
        return false;
    }

    private static void enqueueDtoCandidates(Deque<Object> stack, Object current) {
        if (current instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                pushIfDtoCandidate(stack, entry.getKey());
                pushIfDtoCandidate(stack, entry.getValue());
            }
        } else if (current instanceof Map.Entry<?, ?> entry) {
            pushIfDtoCandidate(stack, entry.getKey());
            pushIfDtoCandidate(stack, entry.getValue());
        } else if (current instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                pushIfDtoCandidate(stack, element);
            }
        } else if (isObjectArray(current)) {
            int length = Array.getLength(current);
            for (int i = 0; i < length; i++) {
                pushIfDtoCandidate(stack, Array.get(current, i));
            }
        }
    }

    private static void pushIfDtoCandidate(Deque<Object> stack, Object value) {
        if (value != null && (value instanceof SandboxDtoMap || isCompositeContainer(value))) {
            stack.push(value);
        }
    }

    private static void markVisitedDtoFree(
            Set<Object> visited,
            SlotTrackingSession.SlotTracker tracker) {
        // No SandboxDtoMap was reachable from any visited container. Cache JDK-owned
        // containers (which OgnlSandboxGuard prevents from being mutated) so repeated
        // evaluations inside <foreach> run in O(1) amortized time.
        for (Object node : visited) {
            if (isCacheableJdkContainer(node)) {
                tracker.markDtoFree(node);
            }
        }
    }

    private static boolean isObjectArray(Object value) {
        return value.getClass().isArray() && !value.getClass().getComponentType().isPrimitive();
    }

    private static boolean isCompositeContainer(Object value) {
        return value instanceof Map<?, ?>
            || value instanceof Map.Entry<?, ?>
            || value instanceof Iterable<?>
            || isObjectArray(value);
    }

    private static boolean isCacheableJdkContainer(Object value) {
        return isCompositeContainer(value) && SandboxParameterBuilder.isJdkOwned(value.getClass());
    }

    @SuppressWarnings("unchecked")
    private static List<SqlNode> readMixedContents(MixedSqlNode node) {
        return (List<SqlNode>) readField(MIXED_CONTENTS_FIELD, node);
    }

    private static String readStaticText(StaticTextSqlNode node) {
        return (String) readField(STATIC_TEXT_FIELD, node);
    }

    private static String readDynamicText(TextSqlNode node) {
        return (String) readField(DYNAMIC_TEXT_FIELD, node);
    }

    private static Field declaredField(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            if (!field.trySetAccessible()) {
                throw new IllegalStateException("mybatis-slot-tracking-field-inaccessible:" + name);
            }
            return field;
        } catch (NoSuchFieldException e) {
            throw new IllegalStateException("mybatis-slot-tracking-field-missing:" + name, e);
        }
    }

    private static Object readField(Field field, Object target) {
        try {
            return field.get(target);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("mybatis-slot-tracking-field-read-failed", e);
        }
    }
}
