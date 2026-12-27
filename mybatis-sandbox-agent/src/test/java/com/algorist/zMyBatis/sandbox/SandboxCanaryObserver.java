package com.algorist.zMyBatis.sandbox;

public final class SandboxCanaryObserver {
    public static volatile boolean CLINIT_RAN = false;

    private SandboxCanaryObserver() {}
}
