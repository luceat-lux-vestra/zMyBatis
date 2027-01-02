package com.algorist.zMyBatis.sandbox;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.apache.ibatis.builder.ParameterMappingTokenHandler;
import org.apache.ibatis.builder.SqlSourceBuilder;
import org.apache.ibatis.builder.xml.XMLMapperEntityResolver;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.mapping.SqlSource;
import org.apache.ibatis.parsing.GenericTokenParser;
import org.apache.ibatis.parsing.PropertyParser;
import org.apache.ibatis.parsing.TokenHandler;
import org.apache.ibatis.parsing.XNode;
import org.apache.ibatis.parsing.XPathParser;
import org.apache.ibatis.reflection.ParamNameResolver;
import org.apache.ibatis.scripting.xmltags.DynamicSqlSource;
import org.apache.ibatis.scripting.xmltags.TextSqlNode;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.session.Configuration;

/**
 * {@link XMLLanguageDriver} subclass registered inside the isolated sandbox {@link Configuration}
 * to track exact {@code #{...}} bind-marker slots and runtime-evaluated {@code ${...}} expressions
 * across XML statements, {@code <script>} annotations, bare dynamic {@code ${...}} scripts, and
 * static {@code RawSqlSource} statements with 100% stock MyBatis 3.6.0 semantics.
 */
final class SlotTrackingLanguageDriver extends XMLLanguageDriver {
    private final SlotTrackingSession session;

    SlotTrackingLanguageDriver(SlotTrackingSession session) {
        this.session = session;
    }

    @Override
    public SqlSource createSqlSource(
            Configuration configuration,
            XNode script,
            Class<?> parameterType) {
        return createSqlSource(configuration, script, parameterType, null);
    }

    @Override
    public SqlSource createSqlSource(
            Configuration configuration,
            XNode script,
            Class<?> parameterType,
            ParamNameResolver paramNameResolver) {
        SlotTrackingSession.SlotTracker tracker = session.newTracker();
        SlotTrackingXmlScriptBuilder builder = new SlotTrackingXmlScriptBuilder(
            configuration,
            script,
            parameterType,
            paramNameResolver,
            tracker
        );
        SqlSource delegate = builder.parseScriptNode();
        boolean dynamic = delegate instanceof DynamicSqlSource;
        return new TrackingSqlSource(session, tracker, delegate, dynamic);
    }

    @Override
    public SqlSource createSqlSource(
            Configuration configuration,
            String script,
            Class<?> parameterType) {
        return createSqlSource(configuration, script, parameterType, null);
    }

    @Override
    public SqlSource createSqlSource(
            Configuration configuration,
            String script,
            Class<?> parameterType,
            ParamNameResolver paramNameResolver) {
        if (script.startsWith("<script>")) {
            XPathParser parser = new XPathParser(
                script,
                false,
                configuration.getVariables(),
                new XMLMapperEntityResolver()
            );
            return createSqlSource(
                configuration,
                parser.evalNode("/script"),
                parameterType,
                paramNameResolver
            );
        }

        String parsed = PropertyParser.parse(script, configuration.getVariables());
        TextSqlNode checker = new TextSqlNode(parsed);
        SlotTrackingSession.SlotTracker tracker = session.newTracker();
        if (checker.isDynamic()) {
            SlotTrackingXmlScriptBuilder.SlotTrackingTextSqlNode dynamicNode =
                new SlotTrackingXmlScriptBuilder.SlotTrackingTextSqlNode(configuration, parsed, tracker);
            SqlSource delegate = new DynamicSqlSource(configuration, dynamicNode, paramNameResolver);
            return new TrackingSqlSource(session, tracker, delegate, true);
        }

        // Exact stock RawSqlSource(Configuration, String, Class<?>, ParamNameResolver) behavior,
        // routing each #{...} token through our PUA sentinel emitter.
        Class<?> clazz = parameterType == null ? Object.class : parameterType;
        List<ParameterMapping> parameterMappings = new ArrayList<>();
        tracker.checkForSentinelCollision(parsed);
        ParameterMappingTokenHandler delegateHandler = new ParameterMappingTokenHandler(
            parameterMappings,
            configuration,
            clazz,
            new HashMap<>(),
            paramNameResolver
        );
        TokenHandler slotHandler = content -> {
            String replacement = delegateHandler.handleToken(content);
            if (!"?".equals(replacement)) {
                throw new IllegalStateException("mybatis-slot-tracking-unexpected-token-replacement");
            }
            return tracker.allocateSentinel();
        };
        String sqlWithSentinels = new GenericTokenParser("#{", "}", slotHandler).parse(parsed);
        SqlSource delegate = SqlSourceBuilder.buildSqlSource(
            configuration,
            sqlWithSentinels,
            parameterMappings
        );
        return new TrackingSqlSource(session, tracker, delegate, false);
    }

    private static final class TrackingSqlSource implements SqlSource {
        private final SlotTrackingSession session;
        private final SlotTrackingSession.SlotTracker tracker;
        private final SqlSource delegate;
        private final boolean dynamic;

        TrackingSqlSource(
                SlotTrackingSession session,
                SlotTrackingSession.SlotTracker tracker,
                SqlSource delegate,
                boolean dynamic) {
            this.session = session;
            this.tracker = tracker;
            this.delegate = delegate;
            this.dynamic = dynamic;
        }

        @Override
        public BoundSql getBoundSql(Object parameterObject) {
            if (dynamic) {
                tracker.reset();
            }
            SlotTrackingSession.enterDtoToStringDeny();
            try {
                BoundSql boundSql = delegate.getBoundSql(parameterObject);
                session.recordExecutedTracker(tracker);
                return boundSql;
            } finally {
                SlotTrackingSession.exitDtoToStringDeny();
            }
        }
    }
}
