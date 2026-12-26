package com.algorist.zMyBatis.sandbox;

/**
 * Pure JDK anchor class with zero references to MyBatis.
 *
 * Used by {@code :mybatis-engine} solely to resolve the local JAR or classes directory of
 * {@code :mybatis-sandbox-agent} before constructing the isolated child {@code URLClassLoader}.
 */
public final class SandboxAgentAnchor {
    private SandboxAgentAnchor() {}
}
