package com.pilot.core.util;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 线程安全的轻量监听器列表：去重注册、安全移除，以及隔离单监听器异常的广播分发。
 *
 * <p>供审批、提问、浏览器接管与证据服务复用，避免各处重复维护 {@link CopyOnWriteArrayList} 与异常吞并循环。
 */
public final class ListenerList<T> {
    private final CopyOnWriteArrayList<T> listeners = new CopyOnWriteArrayList<>();

    public void add(T listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void remove(T listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    /** 逐个回调；单个监听器的运行时异常不会中断后续分发或阻塞主业务流程。 */
    public void broadcast(Consumer<T> action) {
        for (T listener : listeners) {
            try {
                action.accept(listener);
            } catch (RuntimeException ignored) {
                // 广播监听异常不能影响主流程状态流转
            }
        }
    }
}
