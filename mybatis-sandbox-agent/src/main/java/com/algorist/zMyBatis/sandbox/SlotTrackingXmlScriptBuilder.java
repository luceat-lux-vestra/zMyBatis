package com.algorist.zMyBatis.sandbox;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import org.apache.ibatis.builder.ParameterMappingTokenHandler;
import org.apache.ibatis.parsing.GenericTokenParser;
import org.apache.ibatis.parsing.TokenHandler;
import org.apache.ibatis.parsing.XNode;
import org.apache.ibatis.reflection.ParamNameResolver;
import org.apache.ibatis.scripting.xmltags.DynamicContext;
import org.apache.ibatis.scripting.xmltags.MixedSqlNode;
import org.apache.ibatis.scripting.xmltags.OgnlCache;
import org.apache.ibatis.scripting.xmltags.SqlNode;
import org.apache.ibatis.scripting.xmltags.StaticTextSqlNode;
import org.apache.ibatis.scripting.xmltags.TextSqlNode;
import org.apache.ibatis.scripting.xmltags.XMLScriptBuilder;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.type.SimpleTypeRegistry;

/**
 * Stock {@link XMLScriptBuilder} subclass that wraps every {@link StaticTextSqlNode} and
 * {@link TextSqlNode} produced at any nesting depth (including inside {@code <if>},
 * {@code <choose>}, {@code <trim>}, {@code <where>}, {@code <set>}, and {@code <foreach>}) so
 * every {@code #{...}} placeholder emits a dynamically allocated PUA sentinel and every
 * runtime-evaluated {@code ${...}} expression is recorded.
 */
final class SlotTrackingXmlScriptBuilder extends XMLScriptBuilder {
    private static final Field MIXED_CONTENTS_FIELD = declaredField(MixedSqlNode.class, "contents");
    private static final Field STATIC_TEXT_FIELD = declaredField(StaticTextSqlNode.class, "text");
    private static final Field DYNAMIC_TEXT_FIELD = declaredField(TextSqlNode.class, "text");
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

    @Override
    protected MixedSqlNode parseDynamicTags(XNode node) {
        MixedSqlNode mixed = super.parseDynamicTags(node);
        List<SqlNode> original = readMixedContents(mixed);
        List<SqlNode> wrapped = new ArrayList<>(original.size());
        for (SqlNode child : original) {
            if (child instanceof StaticTextSqlNode staticNode) {
                String text = readStaticText(staticNode);
                wrapped.add(new SlotTrackingStaticTextSqlNode(configuration, text, tracker));
            } else if (child instanceof TextSqlNode textNode) {
                String text = readDynamicText(textNode);
                wrapped.add(new SlotTrackingTextSqlNode(configuration, text, tracker));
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
        ParameterMappingTokenHandler delegate = new ParameterMappingTokenHandler(
            context.getParameterMappings(),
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
            tracker.recordRawExpression(content);
            Object parameter = context.getBindings().get(DynamicContext.PARAMETER_OBJECT_KEY);
            if (parameter == null) {
                context.getBindings().put("value", null);
            } else if (SimpleTypeRegistry.isSimpleType(parameter.getClass())) {
                context.getBindings().put("value", parameter);
            }
            Object value = OgnlCache.getValue(content, context.getBindings());
            String rendered = value == null ? "" : String.valueOf(value);
            tracker.checkForSentinelCollision(rendered);
            return rendered;
        }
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
