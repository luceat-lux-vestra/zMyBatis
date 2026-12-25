package com.algorist.zMyBatis.sandbox;

public final class SandboxHostCanary {
    static {
        SandboxCanaryObserver.CLINIT_RAN = true;
    }

    private SandboxHostCanary() {}
}
