package com.pilot.server.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Predicate;

import com.pilot.server.run.RunStarter;
import com.pilot.server.store.QueuedMessageRepository;

/**
 * 会话级消息队列：普通排队消息、引导消息、暂停状态与版本校验。
 *
 * <p>内存缓存与持久化都收敛在这里；调用方拿到的 {@link #inbox(String)} 就是加锁对象，
 * 队列内容的修改必须在同一个同步块里完成，避免检查后入队与运行结束交接互相穿插。
 */
final class SessionQueue {
    private final ConcurrentMap<String, Deque<String>> inboxes = new ConcurrentHashMap<>();
    private final QueuedMessageRepository repository;
    private final Predicate<String> hasActiveRun;

    SessionQueue(QueuedMessageRepository repository, Predicate<String> hasActiveRun) {
        this.repository = repository;
        this.hasActiveRun = hasActiveRun;
    }

    Deque<String> inbox(String sessionId) {
        return inboxes.computeIfAbsent(sessionId, key -> new ArrayDeque<>(repository.load(key)));
    }

    /** 只有存在活动运行时才入队；检查和入队在同一把队列锁内。 */
    boolean enqueue(String sessionId, String encoded) {
        Deque<String> queue = inbox(sessionId);
        synchronized (queue) {
            if (!hasActiveRun.test(sessionId)) {
                return false;
            }
            queue.offer(encoded);
            persist(sessionId, queue);
            return true;
        }
    }

    List<String> contents(String sessionId) {
        Deque<String> queue = inbox(sessionId);
        synchronized (queue) {
            return queue.stream().map(raw -> QueuedMessageCodec.decode(raw).content()).toList();
        }
    }

    List<RunStarter.QueuedMessage> messages(String sessionId) {
        Deque<String> queue = inbox(sessionId);
        synchronized (queue) {
            return entries(queue);
        }
    }

    /** 版本核对、编辑与持久化在同一把队列锁内完成。 */
    boolean update(String sessionId, String revision, Predicate<ArrayList<String>> edit) {
        Deque<String> queue = inbox(sessionId);
        synchronized (queue) {
            if (revision != null && !RunStarter.queueRevision(entries(queue)).equals(revision)) {
                return false;
            }
            ArrayList<String> items = new ArrayList<>(queue);
            if (!edit.test(items)) {
                return false;
            }
            queue.clear();
            queue.addAll(items);
            persist(sessionId, queue);
            return true;
        }
    }

    void persist(String sessionId, Deque<String> queue) {
        repository.save(sessionId, List.copyOf(queue));
    }

    void clear(String sessionId) {
        repository.save(sessionId, List.of());
    }

    List<String> steering(String sessionId) {
        return repository.load("steer:" + sessionId);
    }

    void saveSteering(String sessionId, List<String> messages) {
        repository.save("steer:" + sessionId, messages);
    }

    void saveAll(Map<String, List<String>> queues) {
        repository.saveAll(queues);
    }

    boolean held(String sessionId) {
        return repository.held(sessionId);
    }

    void setHeld(String sessionId, boolean held) {
        repository.setHeld(sessionId, held);
    }

    void clearHold(String sessionId) {
        repository.clearHold(sessionId);
    }

    void forget(String sessionId) {
        inboxes.remove(sessionId);
    }

    private static List<RunStarter.QueuedMessage> entries(Deque<String> queue) {
        return queue.stream().map(QueuedMessageCodec::decode).toList();
    }
}
