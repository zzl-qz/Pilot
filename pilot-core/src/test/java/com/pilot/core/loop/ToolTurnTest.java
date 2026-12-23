package com.pilot.core.loop;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.pilot.core.approval.ApprovalBroker;
import com.pilot.core.event.RunFailureCode;
import com.pilot.core.event.SessionEvent;
import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.permission.PermissionResult;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolResults;
import com.pilot.core.tool.WritesFiles;

class ToolTurnTest {
    private static ToolCall call(String id) {
        return new ToolCall(id, "read_file", Map.of("path", "a.txt"));
    }

    private static LoopContext newContext(List<Message> messages) {
        return new LoopContext(messages, event -> {
        }, history -> {
        }, new LinkedHashSet<>(), new ArrayList<>(), new RuntimeGuidance(), Set.of());
    }

    private static ToolExecutor newExecutor(Tool tool) {
        ToolRegistry registry = new ToolRegistry();
        registry.register(tool);
        return new ToolExecutor(registry, (call, t) -> PermissionResult.allow(), ApprovalBroker.denyAll());
    }

    @Test
    void skipCallsFillsEveryRemainingToolResult() {
        List<Message> messages = new ArrayList<>();
        List<ToolCall> calls = List.of(call("c1"), call("c2"), call("c3"));

        ToolTurn.skipCalls(messages, calls, 1, "用户已纠正当前任务，本次调用未执行。");

        assertEquals(2, messages.size());
        assertEquals("tool", messages.getFirst().role());
        assertEquals("c2", messages.getFirst().toolCallId());
        assertEquals("c3", messages.getLast().toolCallId());
        assertTrue(messages.getFirst().content().contains("用户已纠正"));
    }

    @Test
    void skipCallsFromTheEndAddsNothing() {
        List<Message> messages = new ArrayList<>();

        ToolTurn.skipCalls(messages, List.of(call("c1")), 1, "未执行");

        assertTrue(messages.isEmpty());
    }

    @Test
    void trailingParallelBatchCancellationReturnsCancelledWithoutRecordingOrFinishing() throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        ToolExecutor executor = newExecutor(new BlockingReadTool("read_file", entered));
        List<Message> messages = new ArrayList<>();
        List<String> recordedIds = new ArrayList<>();
        AtomicBoolean finishedCalled = new AtomicBoolean(false);
        AtomicBoolean cancelledCallbackCalled = new AtomicBoolean(false);
        ToolTurn.Callbacks callbacks = new ToolTurn.Callbacks((toolCall, outcome) -> {
            recordedIds.add(toolCall.callId());
            messages.add(Message.tool(toolCall.callId(), outcome.result()));
        }, msg -> {
        }, outcomes -> finishedCalled.set(true), () -> {
        }, () -> {
            cancelledCallbackCalled.set(true);
            return new AgentLoop.Result("cancelled", RunFailureCode.CANCELLED.name(), List.copyOf(messages), List.of(),
                List.of(), List.of());
        });
        ToolTurn.Runtime runtime = new ToolTurn.Runtime(executor, cancelFlag::get, () -> null, null,
            ToolTurn.ParallelPolicy.readOnly(true, c -> true), callbacks);
        ToolTurn turn = new ToolTurn(runtime, newContext(messages));

        Thread canceller = Thread.ofVirtual().start(() -> {
            try {
                if (entered.await(3, TimeUnit.SECONDS)) {
                    cancelFlag.set(true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        ToolTurn.Result result = turn.run(List.of(call("c1"), call("c2")));
        canceller.join(2_000);

        assertNotNull(result.cancelled(), "trailing parallel batch cancellation must return cancelled Result");
        assertTrue(cancelledCallbackCalled.get());
        assertFalse(finishedCalled.get(), "cancelled batch must not invoke finished callback");
        assertTrue(recordedIds.isEmpty(), "cancelled parallel calls must not pollute recorded callbacks");
        assertEquals(2, messages.size(), "every assistant tool_call must still receive a skipped tool message");
        assertTrue(messages.stream().allMatch(m -> ToolResults.isSkipped(m.content())));
    }

    @Test
    void disjointWriteBatchRunsInParallelAndPreservesCallOrder() {
        CountDownLatch allFourEntered = new CountDownLatch(4);
        AtomicBoolean observedConcurrency = new AtomicBoolean(false);
        ToolExecutor executor = newExecutor(new ParallelWriteStub(allFourEntered, observedConcurrency));
        List<Message> messages = new ArrayList<>();
        List<String> recordedIds = new CopyOnWriteArrayList<>();
        ToolTurn.Callbacks callbacks = new ToolTurn.Callbacks((toolCall, outcome) -> {
            recordedIds.add(toolCall.callId());
            messages.add(Message.tool(toolCall.callId(), outcome.result()));
        }, msg -> {
        }, outcomes -> {
        }, () -> {
        }, () -> null);
        ToolTurn.ParallelPolicy parallel = new ToolTurn.ParallelPolicy(true, c -> false,
            c -> Set.of(String.valueOf(c.args().get("path"))), () -> () -> {
            });
        ToolTurn turn =
            new ToolTurn(new ToolTurn.Runtime(executor, Cancellation.none(), () -> null, null, parallel, callbacks),
                newContext(messages));

        List<ToolCall> calls = List.of(new ToolCall("w1", ToolNames.EDIT_FILE, Map.of("path", "src/A.java")),
            new ToolCall("w2", ToolNames.EDIT_FILE, Map.of("path", "src/B.java")),
            new ToolCall("w3", ToolNames.EDIT_FILE, Map.of("path", "src/C.java")),
            new ToolCall("w4", ToolNames.EDIT_FILE, Map.of("path", "src/D.java")));
        ToolTurn.Result result = turn.run(calls);

        assertNull(result.cancelled());
        assertTrue(observedConcurrency.get(), "4 disjoint edit_file calls should execute concurrently");
        assertEquals(List.of("w1", "w2", "w3", "w4"), recordedIds);
        assertEquals(List.of("w1", "w2", "w3", "w4"), messages.stream().map(Message::toolCallId).toList());
    }

    @Test
    void overlappingWriteTargetsStaySerial() {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        ToolExecutor executor = newExecutor(new WriteOverlapProbe(inFlight, maxInFlight));
        List<Message> messages = new ArrayList<>();
        ToolTurn.Callbacks callbacks = new ToolTurn.Callbacks(
            (toolCall, outcome) -> messages.add(Message.tool(toolCall.callId(), outcome.result())), msg -> {
            }, outcomes -> {
            }, () -> {
            }, () -> null);
        ToolTurn.ParallelPolicy parallel = new ToolTurn.ParallelPolicy(true, c -> false,
            c -> Set.of(String.valueOf(c.args().get("path"))), () -> () -> {
            });
        ToolTurn turn =
            new ToolTurn(new ToolTurn.Runtime(executor, Cancellation.none(), () -> null, null, parallel, callbacks),
                newContext(messages));

        List<ToolCall> calls = List.of(new ToolCall("w1", ToolNames.EDIT_FILE, Map.of("path", "src/Same.java")),
            new ToolCall("w2", ToolNames.EDIT_FILE, Map.of("path", "./src\\same.java")));
        turn.run(calls);

        assertEquals(1, maxInFlight.get(), "overlapping normalized targets must execute serially");
        assertEquals(List.of("w1", "w2"), messages.stream().map(Message::toolCallId).toList());
    }

    @Test
    void lexicallyEquivalentWritePathsAndRootOverlapStaySerial() {
        List<List<String>> conflictingBatches = List.of(
            List.of("src/Foo.java", "src/./Foo.java", "src//Foo.java", "src/a/../Foo.java", "src\\a\\..\\Foo.java"),
            List.of("/", "/tmp/Foo.java"), List.of("/", "src/Foo.java"), List.of("C:\\", "c:/src/Foo.java"),
            List.of("../Outside.java", "src/Other.java"), List.of(".", "src/Other.java"));
        for (List<String> paths : conflictingBatches) {
            AtomicInteger inFlight = new AtomicInteger();
            AtomicInteger maxInFlight = new AtomicInteger();
            ToolExecutor executor = newExecutor(new WriteOverlapProbe(inFlight, maxInFlight));
            List<Message> messages = new ArrayList<>();
            ToolTurn.Callbacks callbacks = new ToolTurn.Callbacks(
                (toolCall, outcome) -> messages.add(Message.tool(toolCall.callId(), outcome.result())), msg -> {
                }, outcomes -> {
                }, () -> {
                }, () -> null);
            ToolTurn.ParallelPolicy parallel = new ToolTurn.ParallelPolicy(true, c -> false,
                c -> Set.of(String.valueOf(c.args().get("path"))), () -> () -> {
                });
            ToolTurn turn =
                new ToolTurn(new ToolTurn.Runtime(executor, Cancellation.none(), () -> null, null, parallel, callbacks),
                    newContext(messages));

            List<ToolCall> calls = new ArrayList<>();
            for (int i = 0; i < paths.size(); i++) {
                calls.add(new ToolCall("w" + i, ToolNames.EDIT_FILE, Map.of("path", paths.get(i))));
            }
            turn.run(calls);

            assertEquals(1, maxInFlight.get(), "冲突写路径必须严格串行化：" + paths);
            assertEquals(paths.size(), messages.size());
        }
    }

    @Test
    void disjointLexicallyNormalizedAndDifferentDriveWritePathsRunInParallel() {
        CountDownLatch bothEntered = new CountDownLatch(2);
        AtomicBoolean observedConcurrency = new AtomicBoolean(false);
        ToolExecutor executor = newExecutor(new ParallelWriteStub(bothEntered, observedConcurrency));
        List<Message> messages = new ArrayList<>();
        ToolTurn.Callbacks callbacks = new ToolTurn.Callbacks(
            (toolCall, outcome) -> messages.add(Message.tool(toolCall.callId(), outcome.result())), msg -> {
            }, outcomes -> {
            }, () -> {
            }, () -> null);
        ToolTurn.ParallelPolicy parallel = new ToolTurn.ParallelPolicy(true, c -> false,
            c -> Set.of(String.valueOf(c.args().get("path"))), () -> () -> {
            });
        ToolTurn turn =
            new ToolTurn(new ToolTurn.Runtime(executor, Cancellation.none(), () -> null, null, parallel, callbacks),
                newContext(messages));

        turn.run(List.of(new ToolCall("w1", ToolNames.EDIT_FILE, Map.of("path", "C:\\src\\a\\..\\Alpha.java")),
            new ToolCall("w2", ToolNames.EDIT_FILE, Map.of("path", "D:\\src\\.\\Beta.java"))));

        assertTrue(observedConcurrency.get(), "不同盘符且不重叠的归一化路径应允许并行写");
        assertEquals(List.of("w1", "w2"), messages.stream().map(Message::toolCallId).toList());
    }

    @Test
    void parallelBatchUsesPrivateLocksAndNeverDeadlocksOnExternalMonitors() throws Exception {
        List<Message> messages = new ArrayList<>();
        List<SessionEvent> receivedEvents = new CopyOnWriteArrayList<>();
        Consumer<SessionEvent> externalEvents = receivedEvents::add;
        AtomicBoolean firstPoll = new AtomicBoolean(false);
        Supplier<Message> externalPendingInput = () -> firstPoll.compareAndSet(false, true) ? null : null;
        ToolExecutor executor = newExecutor(new ParallelReadLatch(new CountDownLatch(2), new AtomicBoolean()));
        ToolTurn.Callbacks callbacks = new ToolTurn.Callbacks(
            (toolCall, outcome) -> messages.add(Message.tool(toolCall.callId(), outcome.result())), msg -> {
            }, outcomes -> {
            }, () -> {
            }, () -> null);
        LoopContext context = new LoopContext(messages, externalEvents, history -> {
        }, new LinkedHashSet<>(), new ArrayList<>(), new RuntimeGuidance(), Set.of());
        ToolTurn turn = new ToolTurn(new ToolTurn.Runtime(executor, Cancellation.none(), externalPendingInput, null,
            ToolTurn.ParallelPolicy.readOnly(true, c -> true), callbacks), context);

        CountDownLatch monitorsHeld = new CountDownLatch(1);
        CountDownLatch releaseMonitors = new CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> {
            synchronized (externalEvents) {
                synchronized (externalPendingInput) {
                    monitorsHeld.countDown();
                    try {
                        releaseMonitors.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
        assertTrue(monitorsHeld.await(2, TimeUnit.SECONDS));
        try {
            ToolTurn.Result result = turn.run(List.of(call("r1"), call("r2")));
            assertNull(result.cancelled());
            assertEquals(2, messages.size());
            assertFalse(receivedEvents.isEmpty(), "并行事件仍应正常投递");
        } finally {
            releaseMonitors.countDown();
            holder.join(2_000);
        }
    }

    @Test
    void parallelBatchSupportsUpToSixteenReads() {
        CountDownLatch allSixteenEntered = new CountDownLatch(ToolTurn.MAX_PARALLEL_READS);
        AtomicBoolean reachedSixteen = new AtomicBoolean(false);
        ToolExecutor executor = newExecutor(new ParallelReadLatch(allSixteenEntered, reachedSixteen));
        List<Message> messages = new ArrayList<>();
        ToolTurn.Callbacks callbacks = new ToolTurn.Callbacks(
            (toolCall, outcome) -> messages.add(Message.tool(toolCall.callId(), outcome.result())), msg -> {
            }, outcomes -> {
            }, () -> {
            }, () -> null);
        ToolTurn turn = new ToolTurn(new ToolTurn.Runtime(executor, Cancellation.none(), () -> null, null,
            ToolTurn.ParallelPolicy.readOnly(true, c -> true), callbacks), newContext(messages));

        List<ToolCall> calls = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            calls.add(call("r" + i));
        }
        turn.run(calls);

        assertEquals(16, ToolTurn.MAX_PARALLEL_READS);
        assertTrue(reachedSixteen.get(), "16 parallel reads should run concurrently in one batch");
        assertEquals(16, messages.size());
    }

    private record BlockingReadTool(String name, CountDownLatch entered) implements Tool.ParallelReadOnly {
        @Override
        public Map<String, Object> parameters() {
            return Map.of("type", "object");
        }

        @Override
        public String execute(Map<String, Object> args) {
            entered.countDown();
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ToolResults.skipped("interrupted");
            }
            return "done";
        }
    }

    private record ParallelReadLatch(CountDownLatch latch, AtomicBoolean reached) implements Tool.ParallelReadOnly {
        @Override
        public String name() {
            return "read_file";
        }

        @Override
        public Map<String, Object> parameters() {
            return Map.of("type", "object");
        }

        @Override
        public String execute(Map<String, Object> args) {
            latch.countDown();
            try {
                if (latch.await(2, TimeUnit.SECONDS)) {
                    reached.set(true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "ok";
        }
    }

    private record ParallelWriteStub(CountDownLatch latch,
        AtomicBoolean observedConcurrency) implements Tool, WritesFiles {
        @Override
        public String name() {
            return ToolNames.EDIT_FILE;
        }

        @Override
        public Map<String, Object> parameters() {
            return Map.of("type", "object");
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public String execute(Map<String, Object> args) {
            latch.countDown();
            try {
                if (latch.await(2, TimeUnit.SECONDS)) {
                    observedConcurrency.set(true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "edited " + args.get("path");
        }

        @Override
        public List<String> writtenPaths(Map<String, Object> args) {
            return List.of(String.valueOf(args.get("path")));
        }

        @Override
        public String changedPath(ToolCall call) {
            return String.valueOf(call.args().get("path"));
        }
    }

    private record WriteOverlapProbe(AtomicInteger inFlight, AtomicInteger maxInFlight) implements Tool, WritesFiles {
        @Override
        public String name() {
            return ToolNames.EDIT_FILE;
        }

        @Override
        public Map<String, Object> parameters() {
            return Map.of("type", "object");
        }

        @Override
        public boolean readOnly() {
            return false;
        }

        @Override
        public String execute(Map<String, Object> args) {
            int current = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(current, Math::max);
            try {
                Thread.sleep(60);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                inFlight.decrementAndGet();
            }
            return "edited " + args.get("path");
        }

        @Override
        public List<String> writtenPaths(Map<String, Object> args) {
            return List.of(String.valueOf(args.get("path")));
        }

        @Override
        public String changedPath(ToolCall call) {
            return String.valueOf(call.args().get("path"));
        }
    }
}
