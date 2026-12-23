package com.pilot.core.model;

import java.util.Set;

/**
 * 透明转发能力查询与降级、不改变记账或预算边界的模型客户端包装基类：
 * 子类只需覆盖要拦截的 chat 方法，snapshot() 保持返回包装自身以免拦截被绕过
 */
public abstract class DelegatingModelClient implements ModelClient {

    private final ModelClient delegate; // 被包装的底层模型客户端

    protected DelegatingModelClient(ModelClient delegate) {
        this.delegate = delegate;
    }

    protected final ModelClient delegate() {
        return delegate;
    }

    @Override
    public ModelProfile profile() {
        return delegate.profile();
    }

    @Override
    public ModelCapacity capacity() {
        return delegate.capacity();
    }

    @Override
    public Set<NativeCapability> nativeCapabilities() {
        return delegate.nativeCapabilities();
    }

    @Override
    public boolean disableRejectedCache(Throwable failure) {
        return delegate.disableRejectedCache(failure);
    }

    @Override
    public boolean disableRejectedNativeTools(Throwable failure) {
        return delegate.disableRejectedNativeTools(failure);
    }

    @Override
    public String failover(Throwable failure) {
        return delegate.failover(failure);
    }
}
