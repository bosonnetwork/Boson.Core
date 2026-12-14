/*
 * Copyright (c) 2026 -      bosonnetwork.io
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package io.bosonnetwork.vertx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Timer;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.internal.FutureInternal;
import io.vertx.core.internal.VertxInternal;
import io.vertx.junit5.VertxExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(VertxExtension.class)
public class VertxContextTest {

	@Test
	void testOfValidatesAndUnwrapsDuplicateContext(Vertx vertx) {
		assertThrows(NullPointerException.class, () -> VertxContext.of(null));

		ContextInternal root = ((VertxInternal) vertx).createEventLoopContext();
		ContextInternal duplicate = root.duplicate();
		ContextInternal worker = ((VertxInternal) vertx).createWorkerContext();

		assertThrows(IllegalArgumentException.class, () -> VertxContext.of(worker));

		VertxContext fromRoot = VertxContext.of(root);
		VertxContext fromDup = VertxContext.of(duplicate);
		assertSame(root, fromRoot.context());
		assertSame(root, fromDup.context());
		assertSame(vertx, fromRoot.vertx());
		assertEquals(fromRoot, fromDup);
		assertEquals(fromRoot.hashCode(), fromDup.hashCode());
		assertTrue(fromRoot.toString().startsWith("VertxContext["));
	}

	@Test
	void testOfNewCreatesDistinctEventLoopContexts() throws Exception {
		assertThrows(NullPointerException.class, () -> VertxContext.ofNew(null));

		Vertx multiLoop = Vertx.vertx(new VertxOptions().setEventLoopPoolSize(4));
		try {
			Set<Context> contexts = new HashSet<>();
			Set<Thread> threads = new HashSet<>();
			for (int i = 0; i < 8; i++) {
				VertxContext vc = VertxContext.ofNew(multiLoop);
				assertTrue(vc.context().isEventLoopContext());
				assertSame(multiLoop, vc.vertx());
				contexts.add(vc.context());
				var t = new CompletableFuture<Thread>();
				vc.run(() -> t.complete(Thread.currentThread()));
				threads.add(t.get(5, TimeUnit.SECONDS));
			}
			assertEquals(8, contexts.size());
			assertTrue(threads.size() > 1, "ofNew should distribute across event loops instead of pinning to a sticky loop");
		} finally {
			multiLoop.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
		}
	}

	@Test
	void testOfCurrentOrNewSelectionPolicy(Vertx vertx) throws Exception {
		assertThrows(NullPointerException.class, () -> VertxContext.ofCurrentOrNew(null));

		// Plain thread gets a fresh event-loop context.
		VertxContext fromPlain = VertxContext.ofCurrentOrNew(vertx);
		assertTrue(fromPlain.context().isEventLoopContext());
		assertSame(vertx, fromPlain.vertx());

		// Root event-loop context of the same Vertx is reused.
		ContextInternal root = ((VertxInternal) vertx).createEventLoopContext();
		var reused = new CompletableFuture<VertxContext>();
		root.runOnContext(v -> reused.complete(VertxContext.ofCurrentOrNew(vertx)));
		assertSame(root, reused.get(5, TimeUnit.SECONDS).context());

		// Duplicated event-loop context is NOT captured; gets a fresh root event-loop context.
		ContextInternal dup = root.duplicate();
		var fromDup = new CompletableFuture<VertxContext>();
		dup.runOnContext(v -> fromDup.complete(VertxContext.ofCurrentOrNew(vertx)));
		VertxContext dupResult = fromDup.get(5, TimeUnit.SECONDS);
		assertNotSame(dup, dupResult.context());
		assertNotSame(root, dupResult.context());
		assertFalse(((ContextInternal) dupResult.context()).isDuplicate());

		// Worker context is NOT reused; gets a fresh event-loop context.
		ContextInternal worker = ((VertxInternal) vertx).createWorkerContext();
		var fromWorker = new CompletableFuture<VertxContext>();
		worker.runOnContext(v -> fromWorker.complete(VertxContext.ofCurrentOrNew(vertx)));
		VertxContext workerResult = fromWorker.get(5, TimeUnit.SECONDS);
		assertTrue(workerResult.context().isEventLoopContext());
		assertNotSame(worker, workerResult.context());

		// Foreign Vertx context is NOT reused.
		Vertx other = Vertx.vertx();
		try {
			ContextInternal otherCtx = ((VertxInternal) other).createEventLoopContext();
			var fromOther = new CompletableFuture<VertxContext>();
			otherCtx.runOnContext(v -> fromOther.complete(VertxContext.ofCurrentOrNew(vertx)));
			VertxContext otherResult = fromOther.get(5, TimeUnit.SECONDS);
			assertSame(vertx, otherResult.vertx());
			assertNotSame(otherCtx, otherResult.context());
		} finally {
			other.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
		}
	}

	@Test
	void testIsRunningOnContextAndRunFromWorkerAndDuplicate(Vertx vertx) throws Exception {
		VertxContext vc = VertxContext.ofNew(vertx);
		VertxContext other = VertxContext.ofNew(vertx);

		// Plain thread
		assertFalse(vc.isRunningOnContext());

		// On own event loop: inline execution
		var inlineOk = new CompletableFuture<Boolean>();
		vc.run(() -> {
			assertTrue(vc.isRunningOnContext());
			AtomicBoolean ranInline = new AtomicBoolean();
			vc.run(() -> ranInline.set(true));
			inlineOk.complete(ranInline.get());
		});
		assertTrue(inlineOk.get(5, TimeUnit.SECONDS));

		// On another event loop: dispatches to vc
		var fromOther = new CompletableFuture<Context>();
		other.run(() -> {
			assertFalse(vc.isRunningOnContext());
			vc.run(() -> fromOther.complete(Vertx.currentContext()));
		});
		assertSame(vc.context(), fromOther.get(5, TimeUnit.SECONDS));

		// Inside executeBlocking: worker carries vc.context() as Vertx.currentContext(),
		// yet isRunningOnContext() MUST be false and run() MUST hop back to the event loop.
		var workerCheck = new CompletableFuture<Void>();
		vc.executeBlocking(() -> {
			assertSame(vc.context(), Vertx.currentContext(), "worker thread should carry owning context");
			assertTrue(Context.isOnWorkerThread(), "blocking task must run on worker thread");
			assertFalse(vc.isRunningOnContext(), "worker thread must not count as running on event-loop context");

			AtomicBoolean ranInlineOnWorker = new AtomicBoolean();
			var hopped = new CompletableFuture<Boolean>();
			vc.run(() -> {
				ranInlineOnWorker.set(Context.isOnWorkerThread());
				hopped.complete(Context.isOnEventLoopThread() && vc.isRunningOnContext());
			});
			assertFalse(ranInlineOnWorker.get(), "run() must not execute inline on a worker thread");
			assertTrue(hopped.get(5, TimeUnit.SECONDS), "run() from worker must dispatch onto the event loop");
			return null;
		}).onComplete(ar -> {
			if (ar.succeeded()) {
				workerCheck.complete(null);
			} else {
				workerCheck.completeExceptionally(ar.cause());
			}
		});
		workerCheck.get(5, TimeUnit.SECONDS);

		// On a duplicated context of vc: isRunningOnContext() is false and run() hops onto root context.
		ContextInternal dup = ((ContextInternal) vc.context()).duplicate();
		var dupCheck = new CompletableFuture<Context>();
		dup.runOnContext(v -> {
			assertFalse(vc.isRunningOnContext());
			AtomicBoolean ranInline = new AtomicBoolean();
			vc.run(() -> {
				ranInline.set(Vertx.currentContext() == dup);
				dupCheck.complete(Vertx.currentContext());
			});
			assertFalse(ranInline.get(), "run() must not execute inline on a duplicated context");
		});
		assertSame(vc.context(), dupCheck.get(5, TimeUnit.SECONDS));
	}

	@Test
	void testDeferAlwaysEnqueuesEvenWhenOnContext(Vertx vertx) throws Exception {
		VertxContext vc = VertxContext.ofNew(vertx);
		var ordered = new CompletableFuture<Boolean>();
		vc.run(() -> {
			AtomicBoolean afterDefer = new AtomicBoolean();
			vc.defer(() -> ordered.complete(afterDefer.get() && vc.isRunningOnContext()));
			afterDefer.set(true);
		});
		assertTrue(ordered.get(5, TimeUnit.SECONDS));
	}

	@Test
	void testCallConfinesBothInlineAndOffContextAndNormalizesForeignFutures(Vertx vertx) throws Exception {
		VertxContext vc = VertxContext.ofNew(vertx);
		VertxContext other = VertxContext.ofNew(vertx);

		// Off-context call runs on vc and completes on vc.
		var offCtxResumed = new CompletableFuture<Context>();
		other.run(() -> vc.call(() -> {
			assertTrue(vc.isRunningOnContext());
			return vc.succeededFuture("ok");
		}).onComplete(ar -> offCtxResumed.complete(Vertx.currentContext())));
		assertSame(vc.context(), offCtxResumed.get(5, TimeUnit.SECONDS));

		// Inline call returning a bare Promise.promise() completed on another context MUST still resume on vc.
		var bareResumed = new CompletableFuture<Context>();
		vc.run(() -> {
			Promise<String> bare = Promise.promise();
			vc.call(bare::future).onComplete(ar -> bareResumed.complete(Vertx.currentContext()));
			other.run(() -> bare.complete("bare"));
		});
		assertSame(vc.context(), bareResumed.get(5, TimeUnit.SECONDS));

		// Inline call returning a foreign-context Future MUST still resume on vc.
		var foreignResumed = new CompletableFuture<Context>();
		vc.run(() -> {
			Promise<String> foreign = other.promise();
			vc.call(foreign::future).onComplete(ar -> foreignResumed.complete(Vertx.currentContext()));
			other.run(() -> foreign.complete("foreign"));
		});
		assertSame(vc.context(), foreignResumed.get(5, TimeUnit.SECONDS));

		// Call from worker thread carrying vc's context MUST hop back to vc's event loop.
		var workerCallCheck = new CompletableFuture<Boolean>();
		vc.executeBlocking(() -> {
			assertTrue(Context.isOnWorkerThread());
			var ranOnLoop = new CompletableFuture<Boolean>();
			vc.call(() -> {
				ranOnLoop.complete(Context.isOnEventLoopThread() && vc.isRunningOnContext());
				return vc.succeededFuture("done");
			});
			return ranOnLoop.get(5, TimeUnit.SECONDS);
		}).onComplete(ar -> {
			if (ar.succeeded()) {
				workerCallCheck.complete(ar.result());
			} else {
				workerCallCheck.completeExceptionally(ar.cause());
			}
		});
		assertTrue(workerCallCheck.get(5, TimeUnit.SECONDS));

		// Checked exception and null return translate to context-bound failed futures (both inline & off-context).
		var checkedFailCtx = new CompletableFuture<Context>();
		var checkedCause = new AtomicReference<Throwable>();
		vc.call(() -> {
			throw new IOException("boom");
		}).onComplete(ar -> {
			checkedCause.set(ar.cause());
			checkedFailCtx.complete(Vertx.currentContext());
		});
		assertSame(vc.context(), checkedFailCtx.get(5, TimeUnit.SECONDS));
		assertTrue(checkedCause.get() instanceof IOException);

		var inlineNullFail = new CompletableFuture<Throwable>();
		vc.run(() -> vc.call(() -> null).onFailure(inlineNullFail::complete));
		assertTrue(inlineNullFail.get(5, TimeUnit.SECONDS) instanceof NullPointerException);

		// Public boundary handoff via ContextualFuture.ofCaller answers on caller context, or vc for plain callers.
		var callerCtx = new CompletableFuture<Context>();
		other.run(() -> ContextualFuture.ofCaller(vc.call(() -> vc.succeededFuture("hi")))
				.thenAccept(v -> callerCtx.complete(Vertx.currentContext())));
		assertSame(other.context(), callerCtx.get(5, TimeUnit.SECONDS));

		Context plainFallbackCtx = ContextualFuture.ofCaller(vc.call(() -> vc.succeededFuture("hi")))
				.thenApply(v -> Vertx.currentContext())
				.get(5, TimeUnit.SECONDS);
		assertSame(vc.context(), plainFallbackCtx);
	}

	@Test
	void testPromisesAndImmediateFuturesAreBoundToContext(Vertx vertx) throws Exception {
		VertxContext vc = VertxContext.ofNew(vertx);
		VertxContext other = VertxContext.ofNew(vertx);

		Promise<String> p = vc.promise();
		var promiseHandlerCtx = new CompletableFuture<Context>();
		p.future().onComplete(ar -> promiseHandlerCtx.complete(Vertx.currentContext()));
		other.run(() -> p.complete("value"));
		assertSame(vc.context(), promiseHandlerCtx.get(5, TimeUnit.SECONDS));

		// Late handler on already-succeeded / failed future runs on vc even when attached from other.
		var succCtx = new CompletableFuture<Context>();
		other.run(() -> vc.succeededFuture("ok").onComplete(ar -> succCtx.complete(Vertx.currentContext())));
		assertSame(vc.context(), succCtx.get(5, TimeUnit.SECONDS));

		var voidCtx = new CompletableFuture<Context>();
		other.run(() -> vc.succeededFuture().onComplete(ar -> voidCtx.complete(Vertx.currentContext())));
		assertSame(vc.context(), voidCtx.get(5, TimeUnit.SECONDS));

		var failMsgCtx = new CompletableFuture<Context>();
		other.run(() -> vc.failedFuture("bad").onComplete(ar -> failMsgCtx.complete(Vertx.currentContext())));
		assertSame(vc.context(), failMsgCtx.get(5, TimeUnit.SECONDS));

		var failCauseCtx = new CompletableFuture<Context>();
		other.run(() -> vc.failedFuture(new IllegalStateException("nope"))
				.onComplete(ar -> failCauseCtx.complete(Vertx.currentContext())));
		assertSame(vc.context(), failCauseCtx.get(5, TimeUnit.SECONDS));
	}

	@Test
	void testOnContextAndToFuture(Vertx vertx) throws Exception {
		VertxContext vc = VertxContext.ofNew(vertx);
		VertxContext other = VertxContext.ofNew(vertx);

		// Same-context Future returns itself without wrapping.
		Future<String> own = vc.<String>promise().future();
		assertSame(own, vc.onContext(own));

		// Settled foreign Future becomes an already-settled Future bound to vc.
		Future<String> settledForeign = other.succeededFuture("settled");
		Future<String> boundSettled = vc.onContext(settledForeign);
		assertTrue(boundSettled.succeeded());
		assertEquals("settled", boundSettled.result());
		var settledCtx = new CompletableFuture<Context>();
		other.run(() -> boundSettled.onComplete(ar -> settledCtx.complete(Vertx.currentContext())));
		assertSame(vc.context(), settledCtx.get(5, TimeUnit.SECONDS));

		// Pending bare Future completes on vc, including late handlers.
		Promise<String> bare = Promise.promise();
		Future<String> boundBare = vc.onContext(bare.future());
		var bareCtx = new CompletableFuture<Context>();
		boundBare.onComplete(ar -> bareCtx.complete(Vertx.currentContext()));
		other.run(() -> bare.complete("done"));
		assertSame(vc.context(), bareCtx.get(5, TimeUnit.SECONDS));

		var lateBareCtx = new CompletableFuture<Context>();
		other.run(() -> boundBare.onComplete(ar -> lateBareCtx.complete(Vertx.currentContext())));
		assertSame(vc.context(), lateBareCtx.get(5, TimeUnit.SECONDS));

		// Plain CompletableFuture -> toFuture completes on vc.
		var cf = new CompletableFuture<String>();
		Future<String> fromCf = vc.toFuture(cf);
		var cfCtx = new CompletableFuture<Context>();
		fromCf.onComplete(ar -> cfCtx.complete(Vertx.currentContext()));
		cf.complete("from-cf");
		assertSame(vc.context(), cfCtx.get(5, TimeUnit.SECONDS));

		// Failed plain CompletableFuture -> toFuture fails on vc.
		var failedCf = new CompletableFuture<String>();
		Future<String> fromFailedCf = vc.toFuture(failedCf);
		var failedCfCtx = new CompletableFuture<Context>();
		fromFailedCf.onComplete(ar -> {
			assertTrue(ar.failed());
			failedCfCtx.complete(Vertx.currentContext());
		});
		failedCf.completeExceptionally(new IllegalArgumentException("bad"));
		assertSame(vc.context(), failedCfCtx.get(5, TimeUnit.SECONDS));

		// ContextualFuture on foreign context -> toFuture re-binds to vc; same context stays zero-copy.
		ContextualFuture<String> foreignCf = ContextualFuture.of(other.succeededFuture("x"));
		Future<String> rebound = vc.toFuture(foreignCf);
		var reboundCtx = new CompletableFuture<Context>();
		other.run(() -> rebound.onComplete(ar -> reboundCtx.complete(Vertx.currentContext())));
		assertSame(vc.context(), reboundCtx.get(5, TimeUnit.SECONDS));

		Future<String> ownFuture = vc.succeededFuture("same");
		assertSame(ownFuture, vc.toFuture(ContextualFuture.of(ownFuture)));
	}

	@Test
	void testTimersRunOnBoundContextAndCancelCleanly(Vertx vertx) throws Exception {
		VertxContext vc = VertxContext.ofNew(vertx);
		VertxContext other = VertxContext.ofNew(vertx);

		// One-shot timer scheduled from a foreign context fires on vc.
		var oneShotCtx = new CompletableFuture<Context>();
		other.run(() -> vc.setTimer(10, id -> oneShotCtx.complete(Vertx.currentContext())));
		assertSame(vc.context(), oneShotCtx.get(5, TimeUnit.SECONDS));

		// Periodic timer fires on vc and stops when cancelled.
		AtomicInteger ticks = new AtomicInteger();
		var periodicDone = new CompletableFuture<Context>();
		long[] periodicId = new long[1];
		periodicId[0] = vc.setPeriodic(10, id -> {
			if (ticks.incrementAndGet() >= 2) {
				vc.cancelTimer(id);
				periodicDone.complete(Vertx.currentContext());
			}
		});
		assertSame(vc.context(), periodicDone.get(5, TimeUnit.SECONDS));
		assertNotEquals(0L, ticks.get());

		// Cancelled one-shot timer does not fire.
		AtomicBoolean fired = new AtomicBoolean();
		long cancelledId = vc.setTimer(5_000, id -> fired.set(true));
		assertTrue(vc.cancelTimer(cancelledId));
		assertFalse(fired.get());

		// Timer future completes on vc.
		Timer timer = vc.timer(10, TimeUnit.MILLISECONDS);
		var timerCtx = new CompletableFuture<Context>();
		timer.onComplete(ar -> timerCtx.complete(Vertx.currentContext()));
		assertSame(vc.context(), timerCtx.get(5, TimeUnit.SECONDS));
	}

	@Test
	void testExecuteBlockingCompletesOnContext(Vertx vertx) throws Exception {
		VertxContext vc = VertxContext.ofNew(vertx);
		var res = new CompletableFuture<String>();
		vc.executeBlocking(() -> {
			assertTrue(Context.isOnWorkerThread());
			return "computed";
		}, false).onComplete(ar -> {
			if (ar.succeeded() && vc.isRunningOnContext()) {
				res.complete(ar.result());
			} else {
				res.completeExceptionally(ar.failed() ? ar.cause() : new AssertionError("Not on context"));
			}
		});
		assertEquals("computed", res.get(5, TimeUnit.SECONDS));

		// Failure propagates cleanly.
		var failed = vc.executeBlocking(() -> {
			throw new IllegalStateException("fail-blocking");
		}).toCompletionStage().toCompletableFuture();
		ExecutionException ex = assertThrows(ExecutionException.class, () -> failed.get(5, TimeUnit.SECONDS));
		assertTrue(ex.getCause() instanceof IllegalStateException);
	}

	@Test
	void testOnVertxThreadMovesPlainThreadOntoEventLoop(Vertx vertx) throws Exception {
		Thread callerThread = Thread.currentThread();
		var ranCtx = new CompletableFuture<Context>();
		var completionCtx = new CompletableFuture<Context>();
		var value = new CompletableFuture<String>();

		VertxContext.onVertxThread(vertx, () -> {
			Context current = Vertx.currentContext();
			assertNotNull(current);
			assertTrue(Context.isOnEventLoopThread());
			assertSame(vertx, current.owner());
			assertNotSame(callerThread, Thread.currentThread());
			ranCtx.complete(current);
			return Future.succeededFuture("ok");
		}).onComplete(ar -> {
			completionCtx.complete(Vertx.currentContext());
			if (ar.succeeded()) {
				value.complete(ar.result());
			} else {
				value.completeExceptionally(ar.cause());
			}
		});

		assertEquals("ok", value.get(5, TimeUnit.SECONDS));
		assertSame(ranCtx.get(5, TimeUnit.SECONDS), completionCtx.get(5, TimeUnit.SECONDS));

		// Synchronous exception and null return off-thread translate to failed futures.
		var syncErr = VertxContext.<String>onVertxThread(vertx, () -> {
			throw new IllegalStateException("off-thread-boom");
		}).toCompletionStage().toCompletableFuture();
		ExecutionException ex1 = assertThrows(ExecutionException.class, () -> syncErr.get(5, TimeUnit.SECONDS));
		assertTrue(ex1.getCause() instanceof IllegalStateException);

		var nullRes = VertxContext.<String>onVertxThread(vertx, () -> null)
				.toCompletionStage().toCompletableFuture();
		ExecutionException ex2 = assertThrows(ExecutionException.class, () -> nullRes.get(5, TimeUnit.SECONDS));
		assertTrue(ex2.getCause() instanceof NullPointerException);
	}

	@Test
	void testOnVertxThreadRunsInlineOnSameVertxAndPreservesContext(Vertx vertx) throws Exception {
		ContextInternal root = ((VertxInternal) vertx).createEventLoopContext();
		ContextInternal other = ((VertxInternal) vertx).createEventLoopContext();
		ContextInternal dup = root.duplicate();

		// On a root event-loop context of the same Vertx: inline execution + foreign/bare normalization + error translation.
		var rootCheck = new CompletableFuture<Void>();
		root.runOnContext(v -> {
			var ranInline = new AtomicBoolean();
			Thread caller = Thread.currentThread();
			Promise<String> foreign = other.promise();
			Promise<String> bare = Promise.promise();

			Future<String> foreignRes = VertxContext.onVertxThread(vertx, () -> {
				assertSame(caller, Thread.currentThread());
				assertSame(root, Vertx.currentContext());
				ranInline.set(true);
				return foreign.future();
			});
			assertTrue(ranInline.get());

			Future<String> bareRes = VertxContext.onVertxThread(vertx, bare::future);
			Future<String> syncFail = VertxContext.onVertxThread(vertx, () -> {
				throw new IllegalArgumentException("inline-boom");
			});
			Future<String> nullFail = VertxContext.onVertxThread(vertx, () -> null);

			assertSame(root, ((FutureInternal<?>) foreignRes).context());
			assertSame(root, ((FutureInternal<?>) bareRes).context());
			assertSame(root, ((FutureInternal<?>) syncFail).context());
			assertSame(root, ((FutureInternal<?>) nullFail).context());
			assertTrue(syncFail.failed() && syncFail.cause() instanceof IllegalArgumentException);
			assertTrue(nullFail.failed() && nullFail.cause() instanceof NullPointerException);

			Future.all(
					foreignRes.map(s -> s + ":" + (Vertx.currentContext() == root)),
					bareRes.map(s -> s + ":" + (Vertx.currentContext() == root))
			).onComplete(ar -> {
				if (ar.failed()) {
					rootCheck.completeExceptionally(ar.cause());
				} else if ("f:true".equals(ar.result().resultAt(0)) && "b:true".equals(ar.result().resultAt(1))) {
					rootCheck.complete(null);
				} else {
					rootCheck.completeExceptionally(new AssertionError("Unexpected results: " + ar.result().list()));
				}
			});

			other.runOnContext(x -> {
				foreign.complete("f");
				bare.complete("b");
			});
		});
		rootCheck.get(5, TimeUnit.SECONDS);

		// On a DuplicatedContext of the same Vertx: runs inline and preserves the DuplicatedContext.
		var dupCheck = new CompletableFuture<Context>();
		dup.runOnContext(v -> {
			var ranInline = new AtomicBoolean();
			VertxContext.onVertxThread(vertx, () -> {
				ranInline.set(true);
				assertSame(dup, Vertx.currentContext());
				return Future.succeededFuture("dup-ok");
			}).onComplete(ar -> {
				if (ar.succeeded() && ranInline.get()) {
					dupCheck.complete(Vertx.currentContext());
				} else {
					dupCheck.completeExceptionally(ar.failed() ? ar.cause() : new AssertionError("Did not run inline"));
				}
			});
		});
		assertSame(dup, dupCheck.get(5, TimeUnit.SECONDS));
	}

	@Test
	void testOnVertxThreadDispatchesAcrossForeignVertxInstances(Vertx vertx1) throws Exception {
		Vertx vertx2 = Vertx.vertx();
		try {
			ContextInternal caller = ((VertxInternal) vertx1).createEventLoopContext();
			var workCtx = new CompletableFuture<Context>();
			var resumeCtx = new CompletableFuture<Context>();
			var result = new CompletableFuture<String>();

			caller.runOnContext(v -> VertxContext.onVertxThread(vertx2, () -> {
				workCtx.complete(Vertx.currentContext());
				return Future.succeededFuture("cross-vertx");
			}).onComplete(ar -> {
				resumeCtx.complete(Vertx.currentContext());
				if (ar.succeeded()) {
					result.complete(ar.result());
				} else {
					result.completeExceptionally(ar.cause());
				}
			}));

			assertEquals("cross-vertx", result.get(5, TimeUnit.SECONDS));
			Context ranOn = workCtx.get(5, TimeUnit.SECONDS);
			assertNotNull(ranOn);
			assertSame(vertx2, ranOn.owner());
			assertTrue(ranOn.isEventLoopContext());
			assertSame(caller, resumeCtx.get(5, TimeUnit.SECONDS));
		} finally {
			vertx2.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
		}
	}

	@Test
	void testStaticCallConfinesWorkAndResultToTargetContext(Vertx vertx) throws Exception {
		ContextInternal target = ((VertxInternal) vertx).createEventLoopContext();
		ContextInternal caller = ((VertxInternal) vertx).createEventLoopContext();
		ContextInternal dup = target.duplicate();

		// Off-context call runs on target and completes on target (not caller).
		var offCtxResumed = new CompletableFuture<Context>();
		caller.runOnContext(v -> VertxContext.call(target, () -> {
			assertSame(target, Vertx.currentContext());
			return Future.succeededFuture("ok");
		}).onComplete(ar -> offCtxResumed.complete(Vertx.currentContext())));
		assertSame(target, offCtxResumed.get(5, TimeUnit.SECONDS));

		// Inline call returning a foreign-context future normalizes completion onto target.
		var foreignResumed = new CompletableFuture<Context>();
		target.runOnContext(v -> {
			Promise<String> foreign = caller.promise();
			VertxContext.call(target, foreign::future)
					.onComplete(ar -> foreignResumed.complete(Vertx.currentContext()));
			caller.runOnContext(x -> foreign.complete("foreign"));
		});
		assertSame(target, foreignResumed.get(5, TimeUnit.SECONDS));

		// Preserves an explicit duplicated target context.
		var dupResumed = new CompletableFuture<Context>();
		caller.runOnContext(v -> VertxContext.call(dup, () -> {
			assertSame(dup, Vertx.currentContext());
			return Future.succeededFuture("dup");
		}).onComplete(ar -> dupResumed.complete(Vertx.currentContext())));
		assertSame(dup, dupResumed.get(5, TimeUnit.SECONDS));

		// Checked exception translates to a target-bound failed future.
		var checkedFailCtx = new CompletableFuture<Context>();
		var checkedCause = new AtomicReference<Throwable>();
		caller.runOnContext(v -> VertxContext.call(target, () -> {
			throw new IOException("boom");
		}).onComplete(ar -> {
			checkedCause.set(ar.cause());
			checkedFailCtx.complete(Vertx.currentContext());
		}));
		assertSame(target, checkedFailCtx.get(5, TimeUnit.SECONDS));
		assertTrue(checkedCause.get() instanceof IOException);

		// Rejects null or unsupported Context implementations.
		assertThrows(NullPointerException.class, () -> VertxContext.call(null, () -> Future.succeededFuture()));
		assertThrows(NullPointerException.class, () -> VertxContext.call(target, null));
		Context fake = (Context) Proxy.newProxyInstance(Context.class.getClassLoader(), new Class<?>[] { Context.class },
				(proxy, method, args) -> { throw new UnsupportedOperationException(method.getName()); });
		assertThrows(IllegalArgumentException.class, () -> VertxContext.call(fake, () -> Future.succeededFuture()));
	}
}
