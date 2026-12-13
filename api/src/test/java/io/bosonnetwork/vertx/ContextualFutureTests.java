package io.bosonnetwork.vertx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.internal.VertxInternal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;

import io.bosonnetwork.identifier.InMemoryNode;
import io.bosonnetwork.service.ClientContext;
import io.bosonnetwork.service.FederationContext;
import io.bosonnetwork.utils.Variable;

@ExtendWith(VertxExtension.class)
public class ContextualFutureTests {
	private static void printThreadContext(String prefix) {
		System.out.printf("%s: %s:%d\n", prefix, Thread.currentThread().getName(), Thread.currentThread().getId());
	}

	@Test
	void testFuture(Vertx vertx, VertxTestContext context) {
		Context ctx = vertx.getOrCreateContext();

		Promise<String> promise = Promise.promise();
		Variable<Long> tid = Variable.empty();

		promise.future().andThen(ar -> {
			printThreadContext("Future.andThen");
			context.verify(() -> assertEquals(tid.get(), Thread.currentThread().getId()));
		}).map(s -> {
			printThreadContext("Future.map");
			context.verify(() -> assertEquals(tid.get(), Thread.currentThread().getId()));
			return s + " ==>> mapped";
		}).compose(s -> {
			printThreadContext("Future.compose");
			context.verify(() -> assertEquals(tid.get(), Thread.currentThread().getId()));
			return Future.succeededFuture(s + " ==>> composed");
		}).onComplete(context.succeedingThenComplete());

		ctx.runOnContext(v -> {
			tid.set(Thread.currentThread().getId());
			promise.complete("Hello future");
		});
	}

	@Test
	void testCompletableFuture() {
		CompletableFuture<String> future = CompletableFuture.completedFuture("Foo bar");
		long threadId = Thread.currentThread().getId();

		// NOTICE:
		// The Java SE API for CompletableFuture explicitly states this non-determinism for non-async methods:
		//   Actions supplied for dependent completions of non-async methods may be performed by the thread
		//   that completes the current CompletableFuture, or by any other thread.

		future.thenApply(s -> {
			printThreadContext("Future.thenApply");
			assertEquals(threadId, Thread.currentThread().getId());
			return s + " ==>> applied";
		}).thenCompose(s -> {
			printThreadContext("Future.thenCompose");
			assertEquals(threadId, Thread.currentThread().getId());
			return CompletableFuture.completedFuture(s + " ==>> composed");
		}).thenAccept(s -> {
			printThreadContext("Future.thenAccept");
			assertEquals(threadId, Thread.currentThread().getId());
		}).thenRun(() -> {
			printThreadContext("Future.thenRun");
			assertEquals(threadId, Thread.currentThread().getId());
		}).thenApplyAsync(s -> {
			printThreadContext("Future.thenApplyAsync");
			assertNotEquals(threadId, Thread.currentThread().getId());
			return s + " ==>> appliedAsync";
		}).thenCompose(s -> {
			printThreadContext("Future.thenCompose");
			// main thread or ForkJoinPool.commonPool-worker-*
			assertTrue(threadId == Thread.currentThread().getId() || Thread.currentThread().getName().startsWith("ForkJoinPool.commonPool-worker-"));
			return CompletableFuture.completedFuture(s + " ==>> composed");
		}).thenComposeAsync(s -> {
			printThreadContext("Future.thenComposeAsync");
			assertNotEquals(threadId, Thread.currentThread().getId());
			return CompletableFuture.completedFuture(s + " ==>> composedAsync");
		}).thenCompose(s -> {
			printThreadContext("Future.thenCompose");
			// main thread or ForkJoinPool.commonPool-worker-*
			assertTrue(threadId == Thread.currentThread().getId() || Thread.currentThread().getName().startsWith("ForkJoinPool.commonPool-worker-"));
			return CompletableFuture.completedFuture(s + " ==>> composed");
		}).thenRunAsync(() -> {
			printThreadContext("Future.thenRunAsync");
			assertNotEquals(threadId, Thread.currentThread().getId());
		}).join();
	}

	private static <T> T on(Context context, Supplier<T> action) throws Exception {
		CompletableFuture<T> result = new CompletableFuture<>();
		context.runOnContext(v -> {
			try {
				result.complete(action.get());
			} catch (Throwable error) {
				result.completeExceptionally(error);
			}
		});
		return result.get(5, TimeUnit.SECONDS);
	}

	private static void assertLoop(Context owner) {
		assertSame(owner, Vertx.currentContext());
		assertTrue(Context.isOnEventLoopThread(), Thread.currentThread().getName());
	}

	private static void assertWorker(Context owner) {
		assertSame(owner, Vertx.currentContext());
		assertTrue(Context.isOnWorkerThread(), Thread.currentThread().getName());
	}

	@Test
	void testVertxCompletableFuture(Vertx vertx) throws Exception {
		Context owner = vertx.getOrCreateContext();
		Promise<String> producer = Promise.promise();
		// Registration is on an ordinary Java thread, as it is for a non-Vert.x application.
		CompletableFuture<String> source = ContextualFuture.ofCaller(owner, producer.future());
		CompletableFuture<Void> terminal = source.thenApply(value -> {
			assertLoop(owner);
			return value;
		}).thenAcceptAsync(value -> {
			assertWorker(owner);
			assertEquals("hello", value);
		}).thenRun(() -> assertLoop(owner)).thenComposeAsync(v -> {
			assertWorker(owner);
			return CompletableFuture.completedFuture("done");
		}).thenAccept(value -> {
			assertLoop(owner);
			assertEquals("done", value);
		});

		producer.complete("hello");
		terminal.get(5, TimeUnit.SECONDS);
		source.thenRun(() -> assertLoop(owner)).get(5, TimeUnit.SECONDS);
	}

	@Test
	void bareFutureUsesCompletingContextForAsyncActions(Vertx vertx) throws Exception {
		var owner = vertx.getOrCreateContext();
		var producer = Promise.<String>promise();
		var source = ContextualFuture.of(producer);
		var terminal = source.thenRunAsync(() -> assertWorker(owner)).thenRun(() -> assertLoop(owner));
		owner.runOnContext(v -> producer.complete("done"));
		terminal.get(5, TimeUnit.SECONDS);
	}

	@Test
	void defaultAsyncIsUnorderedAndDoesNotBlockOrderedContextWork(Vertx vertx) throws Exception {
		ContextInternal owner = ((VertxInternal) vertx).createEventLoopContext();
		var source = ContextualFuture.of(owner.succeededFuture("ok"));
		var bothStarted = new CountDownLatch(2);
		var release = new CountDownLatch(1);
		Runnable blockingAsync = () -> {
			assertWorker(owner);
			bothStarted.countDown();
			try {
				assertTrue(release.await(5, TimeUnit.SECONDS));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError(e);
			}
		};
		var first = source.thenRunAsync(blockingAsync);
		var second = source.thenRunAsync(blockingAsync);
		assertTrue(bothStarted.await(5, TimeUnit.SECONDS), "default async stages should not serialize");

		// An ordered executeBlocking task on the same context must not be blocked by user async stages.
		String orderedResult = owner.executeBlocking(() -> "ordered")
				.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
		assertEquals("ordered", orderedResult);

		release.countDown();
		CompletableFuture.allOf(first, second).get(5, TimeUnit.SECONDS);
	}

	@Test
	void ofCallerFallbackPreservesAlreadyBoundSource(Vertx vertx) throws Exception {
		ContextInternal sourceCtx = ((VertxInternal) vertx).createEventLoopContext();
		ContextInternal fallbackCtx = ((VertxInternal) vertx).createEventLoopContext();

		// Already-bound source keeps its own context when called off Vert.x.
		var bound = ContextualFuture.ofCaller(fallbackCtx, sourceCtx.succeededFuture("bound"));
		bound.thenRun(() -> assertLoop(sourceCtx)).get(5, TimeUnit.SECONDS);

		// Unbound source falls back to the supplied context when called off Vert.x.
		var bare = ContextualFuture.ofCaller(fallbackCtx, Future.succeededFuture("bare"));
		bare.thenRun(() -> assertLoop(fallbackCtx)).get(5, TimeUnit.SECONDS);
	}

	@Test
	void standaloneTimeoutDoesNotRunCallbacksOnTheScheduler() throws Exception {
		var source = ContextualFuture.of(Promise.<String>promise());
		var terminal = source.handle((v, e) -> {
			assertInstanceOf(TimeoutException.class, e);
			return Thread.currentThread().getName();
		});
		source.orTimeout(1, TimeUnit.MILLISECONDS);
		assertNotEquals("CompletableFutureDelayScheduler", terminal.get(5, TimeUnit.SECONDS));
	}

	@Test
	void asyncMethodsUseTheBoundContextEvenWhenRegisteredElsewhere(Vertx vertx) throws Exception {
		ContextInternal owner = ((VertxInternal) vertx).createEventLoopContext();
		Context other = ((VertxInternal) vertx).createEventLoopContext();
		CompletableFuture<Integer> source = ContextualFuture.of(owner.succeededFuture(1));
		CompletableFuture<Integer> failed = ContextualFuture.of(owner.failedFuture("failed"));
		CompletableFuture<Integer> supplied = source.newIncompleteFuture();
		Runnable worker = () -> assertWorker(owner);
		CompletableFuture<Integer> right = CompletableFuture.completedFuture(2);
		List<CompletableFuture<?>> stages = List.of(
				on(other, () -> source.thenApplyAsync(v -> { worker.run(); return v; })),
				source.thenRunAsync(worker),
				source.thenAcceptAsync(v -> worker.run()),
				source.thenComposeAsync(v -> { worker.run(); return right; }),
				source.whenCompleteAsync((v, e) -> worker.run()),
				source.handleAsync((v, e) -> { worker.run(); return v; }),
				failed.exceptionallyAsync(e -> { worker.run(); return 1; }),
				failed.exceptionallyComposeAsync(e -> { worker.run(); return right; }),
				source.thenCombineAsync(right, (x, y) -> { worker.run(); return x + y; }),
				source.thenAcceptBothAsync(right, (x, y) -> worker.run()),
				source.runAfterBothAsync(right, worker),
				source.applyToEitherAsync(right, v -> { worker.run(); return v; }),
				source.acceptEitherAsync(right, v -> worker.run()),
				source.runAfterEitherAsync(right, worker),
				supplied.completeAsync(() -> { worker.run(); return 3; }));

		for (CompletableFuture<?> stage : stages)
			stage.thenRun(() -> assertLoop(owner)).get(5, TimeUnit.SECONDS);
	}

	@Test
	void twoInputStagesReturnToTheReceiver(Vertx vertx) throws Exception {
		ContextInternal owner = ((VertxInternal) vertx).createEventLoopContext();
		ContextInternal other = ((VertxInternal) vertx).createEventLoopContext();
		Promise<Integer> first = owner.promise();
		Promise<Integer> last = other.promise();
		var left = ContextualFuture.of(first);
		var right = ContextualFuture.of(last);
		var plain = new CompletableFuture<Integer>();
		Runnable check = () -> assertLoop(owner);
		List<CompletableFuture<?>> stages = List.of(
				left.thenCombine(right, (a, b) -> { check.run(); return a + b; }),
				left.thenAcceptBoth(right, (a, b) -> check.run()),
				left.runAfterBoth(right, check),
				left.thenCombine(plain, (a, b) -> { check.run(); return a + b; }),
				ContextualFuture.allOf(left, right),
				on(owner, () -> ContextualFuture.allOf(List.of(right, left))));
		on(owner, () -> first.tryComplete(1));
		on(other, () -> last.tryComplete(2));
		plain.complete(3);
		for (var stage : stages)
			stage.thenRun(check).get(5, TimeUnit.SECONDS);

		Promise<Integer> slow = owner.promise();
		Promise<Integer> fast = other.promise();
		var a = ContextualFuture.of(slow);
		var b = ContextualFuture.of(fast);
		List<CompletableFuture<?>> races = List.of(
				a.applyToEither(b, v -> { check.run(); return v; }),
				a.acceptEither(b, v -> check.run()),
				a.runAfterEither(b, check),
				ContextualFuture.anyOf(a, b),
				on(owner, () -> ContextualFuture.anyOf(List.of(b, a))));
		on(other, () -> fast.tryComplete(2));
		for (var stage : races)
			stage.thenRun(check).get(5, TimeUnit.SECONDS);
		slow.complete(1);
	}

	@Test
	void explicitExecutorOnlyRunsTheRequestedAction(Vertx vertx) throws Exception {
		Context owner = vertx.getOrCreateContext();
		Context other = ((VertxInternal) vertx).createEventLoopContext();
		CompletableFuture<String> source = ContextualFuture.ofCaller(owner, Future.succeededFuture("ok"));
		var result = source.thenCombineAsync(CompletableFuture.completedFuture("!"), (v, w) -> {
			assertLoop(other);
			return v + w;
		}, task -> other.runOnContext(v -> task.run())).thenApply(v -> {
			assertLoop(owner);
			return v;
		});
		assertEquals("ok!", result.get(5, TimeUnit.SECONDS));
	}

	@Test
	void aggregatesAndBothWaitForTheRightOutcome() {
		var failure = new IllegalStateException("first failed");
		var first = ContextualFuture.<Integer>failedFuture(failure);
		var second = ContextualFuture.of(Promise.<Integer>promise());
		var both = first.thenCombine(second, Integer::sum);
		var all = ContextualFuture.allOf(first, second);
		var any = ContextualFuture.anyOf(first, second);
		assertFalse(both.isDone());
		assertFalse(all.isDone());
		assertFalse(any.isDone());
		second.complete(2);
		assertSame(failure, assertThrows(CompletionException.class, both::join).getCause());
		assertSame(failure, assertThrows(CompletionException.class, all::join).getCause());
		assertTrue(any.isDone());
		assertFalse(any.isCompletedExceptionally());
		var secondFailure = new IllegalStateException("second failed");
		var allFailedAny = ContextualFuture.anyOf(first, ContextualFuture.<Integer>failedFuture(secondFailure));
		assertThrows(CompletionException.class, allFailedAny::join);
		assertTrue(ContextualFuture.allOf().isDone());
		assertTrue(ContextualFuture.anyOf().isDone());
	}

	@Test
	void immediateFactoriesCompleteImmediatelyAndRejectMutation(Vertx vertx) throws Exception {
		Context owner = vertx.getOrCreateContext();
		var failure = new IllegalStateException("failed");
		Supplier<List<ContextualFuture<?>>> create = () -> List.of(
				ContextualFuture.succeededFuture(), ContextualFuture.succeededFuture(42),
				ContextualFuture.failedFuture(failure), ContextualFuture.failedFuture("failed"),
				ContextualFuture.of(CompletableFuture.completedFuture(42)),
				ContextualFuture.of(CompletableFuture.failedFuture(failure)));
		for (var results : List.of(create.get(), on(owner, create))) {
			for (var result : results) {
				assertTrue(result.isDone());
				assertFalse(result.complete(null));
				assertFalse(result.completeExceptionally(failure));
				assertFalse(result.cancel(false));
				assertTrue(CompletableFuture.allOf(result).isDone());
			}
			assertEquals(42, results.get(1).join());
			assertSame(failure, results.get(2).toVertxFuture().cause());
			assertEquals("failed", results.get(3).toVertxFuture().cause().getMessage());
			assertEquals(42, results.get(4).join());
			assertSame(failure, results.get(5).toVertxFuture().cause());
		}
	}

	@Test
	void settledInputsAreReboundAndIsolatedFromObtrusion(Vertx vertx) throws Exception {
		ContextInternal owner = ((VertxInternal) vertx).createEventLoopContext();
		Context caller = ((VertxInternal) vertx).createEventLoopContext();
		var failure = new IllegalStateException("failed");
		for (var input : List.of(owner.succeededFuture(42), owner.<Integer>failedFuture(failure))) {
			var rebound = on(caller, () -> ContextualFuture.ofCaller(input));
			rebound.handle((value, cause) -> {
				assertLoop(caller);
				assertEquals(input.result(), value);
				assertSame(input.cause(), cause);
				return null;
			}).get(5, TimeUnit.SECONDS);
		}
		Promise<Integer> producer = owner.promise();
		producer.complete(42);
		var wrapper = ContextualFuture.of(producer);
		wrapper.obtrudeValue(43);
		assertEquals(42, producer.future().result());
		assertEquals(43, wrapper.join());
	}

	@Test
	void immediateAndBridgedFuturesCaptureTheContext(Vertx vertx) throws Exception {
		Context owner = vertx.getOrCreateContext();
		var plain = new CompletableFuture<Integer>();
		var bridged = on(owner, () -> ContextualFuture.of(plain));
		var success = on(owner, () -> ContextualFuture.succeededFuture(1));
		var failure = on(owner, () -> ContextualFuture.failedFuture("failed"));
		var dependent = success.<Integer>newIncompleteFuture();
		var late = bridged.thenRun(() -> assertLoop(owner));
		plain.complete(2);
		late.get(5, TimeUnit.SECONDS);
		dependent.complete(3);
		for (CompletableFuture<?> stage : List.of(bridged, success, failure, dependent,
				success.copy(), success.minimalCompletionStage().toCompletableFuture())) {
			stage.handle((v, e) -> { assertLoop(owner); return null; }).get(5, TimeUnit.SECONDS);
		}
	}

	@Test
	void immediateApiResponsesKeepTheCallerForLateHandlers(Vertx vertx) throws Exception {
		var node = new InMemoryNode();
		var id = node.getId();
		var federation = FederationContext.open(node, null);
		var auth = ClientContext.allowAll(node).getAuthenticator();
		Context caller = vertx.getOrCreateContext();
		var answers = on(caller, () -> List.of(
				node.subscribeValue(id, update -> { }),
				node.subscribePeer(id, update -> { }),
				federation.admit(id),
				federation.describe(id),
				auth.authenticateUser(id),
				auth.authenticateDevice(id, id, "localhost")));
		for (CompletableFuture<?> answer : answers) {
			assertTrue(answer.isDone());
			answer.handle((value, failure) -> {
				assertLoop(caller);
				return null;
			}).thenRunAsync(() -> assertWorker(caller)).get(5, TimeUnit.SECONDS);
		}
	}

	@Test
	void alreadySettledReceiverWinsEvenOnAnotherContext(Vertx vertx) throws Exception {
		ContextInternal owner = ((VertxInternal) vertx).createEventLoopContext();
		Context caller = ((VertxInternal) vertx).createEventLoopContext();
		var first = ContextualFuture.of(owner.succeededFuture(1));
		var either = on(caller, () -> first.applyToEither(CompletableFuture.completedFuture(2), value -> {
			assertLoop(owner);
			return value;
		}));
		assertEquals(1, either.get(5, TimeUnit.SECONDS));
	}

	@Test
	void outsideCompletionAndTimeoutsLeaveTheProducerAlone(Vertx vertx) throws Exception {
		Context owner = vertx.getOrCreateContext();
		for (String mode : List.of("cancel", "complete", "fail", "timeout", "fallback")) {
			Promise<String> producer = ((ContextInternal) owner).promise();
			var source = ContextualFuture.of(producer);
			var terminal = source.handle((value, error) -> {
				assertLoop(owner);
				switch (mode) {
					case "cancel" -> assertInstanceOf(CancellationException.class, error);
					case "fail" -> assertInstanceOf(IllegalArgumentException.class, error);
					case "timeout" -> assertInstanceOf(TimeoutException.class, error);
					default -> assertEquals(mode, value);
				}
				return true;
			});
			switch (mode) {
				case "cancel" -> source.cancel(false);
				case "complete" -> source.complete(mode);
				case "fail" -> source.completeExceptionally(new IllegalArgumentException());
				case "timeout" -> source.orTimeout(10, TimeUnit.MILLISECONDS);
				case "fallback" -> source.completeOnTimeout(mode, 0, TimeUnit.MILLISECONDS);
			}
			assertTrue(terminal.get(5, TimeUnit.SECONDS));
			assertFalse(producer.future().isComplete());
			producer.complete("independent");
		}
	}

	@Test
	void forcingAResultReleasesExistingDependentsAndKeepsTheContext(Vertx vertx) throws Exception {
		Context owner = vertx.getOrCreateContext();
		var producer = Promise.<String>promise();
		var source = ContextualFuture.ofCaller(owner, producer.future());
		var before = source.thenApply(value -> { assertLoop(owner); return value; });
		source.obtrudeValue("forced");
		assertEquals("forced", before.get(5, TimeUnit.SECONDS));
		producer.complete("too late");
		assertEquals("forced", source.join());
		source.thenRun(() -> assertLoop(owner)).get(5, TimeUnit.SECONDS);
		var error = new IllegalStateException("forced");
		var pending = source.<String>newIncompleteFuture();
		var observed = pending.handle((v, e) -> { assertLoop(owner); return e; });
		pending.obtrudeException(error);
		assertSame(error, observed.get(5, TimeUnit.SECONDS));
		var minimal = (CompletableFuture<String>) source.minimalCompletionStage();
		assertThrows(UnsupportedOperationException.class, () -> minimal.obtrudeValue("changed"));
		assertThrows(UnsupportedOperationException.class, () -> minimal.obtrudeException(error));
	}

	@Test
	void testVertxCompletableFutureGetCompleted() throws Exception {
		ContextualFuture<String> future = ContextualFuture.succeededFuture("Foo bar");
		assertEquals("Foo bar", future.get());
	}

	@Test
	void testVertxCompletableFutureGet(Vertx vertx, VertxTestContext context) throws Exception {
		var ctx = vertx.getOrCreateContext();

		Promise<String> promise = Promise.promise();
		ctx.runOnContext(v -> promise.complete("Foo bar"));

		ContextualFuture<String> future = ContextualFuture.of(promise.future());
		assertEquals("Foo bar", future.get());
		context.completeNow();
	}

	@Test
	void testWhenCompleteContract() {
		// (1) success + action does not throw -> value passes through; action observes (value, null)
		var observed = new java.util.concurrent.atomic.AtomicReference<String>();
		Future<String> ok = ContextualFuture.<String>succeededFuture("v")
				.whenComplete((val, err) -> observed.set(val + "/" + err))
				.toVertxFuture();
		assertTrue(ok.succeeded());
		assertEquals("v", ok.result());
		assertEquals("v/null", observed.get());

		// (2) failure + action does not throw -> original cause propagates
		RuntimeException boom = new RuntimeException("boom");
		Future<String> failed = ContextualFuture.<String>failedFuture(boom)
				.whenComplete((val, err) -> { })
				.toVertxFuture();
		assertTrue(failed.failed());
		assertEquals(boom, failed.cause());

		// (3) success + action throws -> result fails with the action's exception
		RuntimeException actionEx = new RuntimeException("action");
		Future<String> successActionThrows = ContextualFuture.<String>succeededFuture("v")
				.whenComplete((val, err) -> { throw actionEx; })
				.toVertxFuture();
		assertTrue(successActionThrows.failed());
		assertEquals(actionEx, successActionThrows.cause());

		// (4) failure + action throws -> result keeps the ORIGINAL cause, not the action's
		Future<String> failureActionThrows = ContextualFuture.<String>failedFuture(boom)
				.whenComplete((val, err) -> { throw actionEx; })
				.toVertxFuture();
		assertTrue(failureActionThrows.failed());
		assertEquals(boom, failureActionThrows.cause());
	}

	@Test
	void testVertxCompletableFutureGetInVertxContext(Vertx vertx) throws Exception {
		var ctx = vertx.getOrCreateContext();
		var pending = ContextualFuture.of(Promise.<String>promise());
		var ready = ContextualFuture.succeededFuture("ready");
		Runnable check = () -> {
			assertThrows(IllegalStateException.class, pending::get);
			assertThrows(IllegalStateException.class, pending::join);
			assertThrows(IllegalStateException.class, () -> pending.get(1, TimeUnit.SECONDS));
			assertEquals("ready", ready.join());
		};
		on(ctx, () -> { check.run(); return null; });
		ctx.executeBlocking(() -> { check.run(); return null; })
				.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
	}

	// A pending future that is not a promise: completed only by what produces it, like an HTTP call's.
	private static Future<String> pendingSource(Promise<String> producer) {
		Future<String> source = producer.future().map(v -> v);
		assertFalse(source instanceof Promise<?>, "the test needs a source that is not a promise");
		return source;
	}

	@Test
	void completeFromOutsideWinsOverTheSource() throws Exception {
		Promise<String> producer = Promise.promise();
		ContextualFuture<String> f = ContextualFuture.of(pendingSource(producer));
		CompletableFuture<String> dependent = f.thenApply(v -> v + "!");

		assertTrue(f.complete("outside"));
		assertTrue(f.isDone());
		assertEquals("outside", f.get());
		assertEquals("outside", f.getNow("pending"));
		assertEquals("outside!", dependent.get(5, TimeUnit.SECONDS));

		// The source's own result comes too late, and is ignored.
		producer.complete("source");
		assertEquals("outside", f.join());
		assertFalse(f.complete("again"));
	}

	@Test
	void completeExceptionallyFromOutside() {
		ContextualFuture<String> f = ContextualFuture.of(pendingSource(Promise.promise()));
		IllegalStateException failure = new IllegalStateException("outside");
		assertTrue(f.completeExceptionally(failure));
		assertTrue(f.isCompletedExceptionally());
		ExecutionException e = assertThrows(ExecutionException.class, f::get);
		assertSame(failure, e.getCause());
		CompletionException ce = assertThrows(CompletionException.class, f::join);
		assertSame(failure, ce.getCause());
	}

	@Test
	void orTimeoutFailsThisFuture() {
		ContextualFuture<String> f = ContextualFuture.of(pendingSource(Promise.promise()));
		assertSame(f, f.orTimeout(200, TimeUnit.MILLISECONDS));
		// The caller keeps waiting on the future it holds, not on a new one.
		ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
		assertInstanceOf(java.util.concurrent.TimeoutException.class, e.getCause());
	}

	@Test
	void completeOnTimeoutCompletesThisFuture() throws Exception {
		ContextualFuture<String> f = ContextualFuture.of(pendingSource(Promise.promise()));
		assertSame(f, f.completeOnTimeout("fallback", 200, TimeUnit.MILLISECONDS));
		assertEquals("fallback", f.get(5, TimeUnit.SECONDS));
	}

	@Test
	void aTimeoutDoesNotOverrideAnEarlierResult() throws Exception {
		Promise<String> producer = Promise.promise();
		ContextualFuture<String> f = ContextualFuture.of(pendingSource(producer))
				.orTimeout(300, TimeUnit.MILLISECONDS);
		producer.complete("in time");
		assertEquals("in time", f.get(5, TimeUnit.SECONDS));
		TimeUnit.MILLISECONDS.sleep(500);
		assertEquals("in time", f.get());
		assertFalse(f.isCompletedExceptionally());
	}

	@Test
	void cancelCancelsTheFuture() throws Exception {
		Promise<String> producer = Promise.promise();
		ContextualFuture<String> f = ContextualFuture.of(pendingSource(producer));
		CompletableFuture<String> dependent = f.thenApply(v -> v);
		var cancelledInCallback = new AtomicReference<Boolean>();
		f.whenComplete((value, cause) -> cancelledInCallback.set(f.isCancelled()));

		assertTrue(f.cancel(false));
		assertTrue(f.isCancelled());
		assertEquals(Boolean.TRUE, cancelledInCallback.get());
		assertTrue(f.isDone());
		assertThrows(CancellationException.class, f::get);
		assertThrows(CancellationException.class, f::join);
		assertFalse(dependent.isCancelled());
		ExecutionException e = assertThrows(ExecutionException.class, () -> dependent.get(5, TimeUnit.SECONDS));
		assertInstanceOf(CancellationException.class, e.getCause());

		// Still cancelled after the operation behind it finishes; cancelling again reports so.
		producer.complete("late");
		assertTrue(f.isCancelled());
		assertTrue(f.cancel(true));

		// A future that already completed cannot be cancelled.
		ContextualFuture<String> done = ContextualFuture.succeededFuture("done");
		assertFalse(done.cancel(true));
		assertFalse(done.isCancelled());
		assertEquals("done", done.get());
	}

	@Test
	void aDirectCancellationCauseCancelsTheFuture() {
		var cause = new CancellationException("cancelled");
		var explicitlyCompleted = ContextualFuture.of(Promise.<String>promise().future());
		assertTrue(explicitlyCompleted.completeExceptionally(cause));
		var javaFuture = CompletableFuture.<String>failedFuture(cause);
		for (var future : List.of(explicitlyCompleted, ContextualFuture.<String>failedFuture(cause),
				ContextualFuture.of(javaFuture), ContextualFuture.of(Future.<String>failedFuture(cause)))) {
			assertTrue(future.isCancelled());
			for (var copy : List.of(future.copy(), future.minimalCompletionStage().toCompletableFuture())) {
				assertFalse(copy.isCancelled());
				assertSame(cause, assertThrows(CompletionException.class, copy::join).getCause());
			}
			assertTrue(future.cancel(true));
			assertSame(cause, assertThrows(CancellationException.class, future::get));
			assertSame(cause, assertThrows(CancellationException.class, future::join));
			assertSame(cause, assertThrows(CancellationException.class, () -> future.getNow("pending")));
		}
	}

	@Test
	void cancellationPropagatesAsADependentFailure() {
		var source = ContextualFuture.of(Promise.<String>promise().future());
		var cause = new CancellationException("cancelled");
		var mapped = source.thenApply(String::length);
		var observed = new AtomicReference<Throwable>();
		mapped.whenComplete((value, error) -> observed.set(error));
		List<CompletableFuture<?>> dependents = List.of(mapped, source.copy(),
				source.minimalCompletionStage().toCompletableFuture(),
				ContextualFuture.allOf(source), ContextualFuture.anyOf(source),
				ContextualFuture.succeededFuture("ready").thenCompose(value -> source));
		source.completeExceptionally(cause);

		for (var dependent : dependents) {
			assertFalse(dependent.isCancelled());
			var failure = assertThrows(CompletionException.class, dependent::join);
			assertSame(cause, failure.getCause());
			assertSame(failure, assertThrows(CompletionException.class, () -> dependent.getNow(null)));
			assertSame(cause, assertThrows(ExecutionException.class, dependent::get).getCause());
			assertSame(cause, assertThrows(ExecutionException.class, () -> dependent.get(1, TimeUnit.SECONDS)).getCause());
		}
		assertSame(assertThrows(CompletionException.class, mapped::join), observed.get());
	}

	@Test
	void cancellingADependentSkipsItsActionWhenTheSourceCompletes() {
		var source = ContextualFuture.of(Promise.<String>promise().future());
		var other = new CompletableFuture<String>();
		var actions = new AtomicInteger();
		List<CompletableFuture<?>> dependents = List.of(
				source.thenApply(value -> actions.incrementAndGet()),
				source.thenCompose(value -> CompletableFuture.completedFuture(actions.incrementAndGet())),
				source.whenComplete((value, cause) -> actions.incrementAndGet()),
				source.handle((value, cause) -> actions.incrementAndGet()),
				source.thenCombine(other, (a, b) -> actions.incrementAndGet()),
				source.applyToEither(other, value -> actions.incrementAndGet()));

		for (var dependent : dependents)
			assertTrue(dependent.cancel(false));
		assertFalse(source.isDone());
		assertFalse(other.isDone());
		source.complete("source");
		other.complete("other");
		assertEquals(0, actions.get());

		var failed = ContextualFuture.of(Promise.<String>promise().future());
		var recovered = failed.exceptionally(cause -> {
			actions.incrementAndGet();
			return "recovered";
		});
		assertTrue(recovered.cancel(false));
		failed.completeExceptionally(new IllegalStateException("failed"));
		assertEquals(0, actions.get());
	}

	@Test
	void cancellingAnAsyncDependentSkipsItsQueuedAction() {
		var queued = new ArrayList<Runnable>();
		var actions = new AtomicInteger();
		var source = ContextualFuture.of(Promise.<String>promise().future());
		var dependent = source.thenApplyAsync(value -> actions.incrementAndGet(), queued::add);
		source.complete("ready");
		assertEquals(1, queued.size());
		assertTrue(dependent.cancel(false));

		queued.get(0).run();
		assertEquals(0, actions.get());
		assertTrue(dependent.isCancelled());
		assertEquals("ready", source.join());
	}

	@Test
	void cancellationThrownByCompleteAsyncFailsTheFuture() {
		var future = ContextualFuture.of(Promise.<String>promise().future());
		var cause = new CancellationException("supplier failed");
		future.completeAsync(() -> {
			throw cause;
		}, Runnable::run);

		assertFalse(future.isCancelled());
		assertTrue(future.isDone());
		assertSame(cause, assertThrows(CompletionException.class, future::join).getCause());
	}

	@Test
	void obtrudeReplacesTheResult() throws Exception {
		ContextualFuture<String> f = ContextualFuture.succeededFuture("first");
		f.obtrudeValue("second");
		assertEquals("second", f.get());
		assertEquals("second", f.join());

		IllegalStateException failure = new IllegalStateException("third");
		f.obtrudeException(failure);
		assertTrue(f.isCompletedExceptionally());
		ExecutionException e = assertThrows(ExecutionException.class, f::get);
		assertSame(failure, e.getCause());
	}

	@Test
	void composedStagesComeBackToTheSourceContext(Vertx vertx, VertxTestContext testContext) {
		Context caller = ((VertxInternal) vertx).createEventLoopContext();
		Context other = ((VertxInternal) vertx).createEventLoopContext();
		caller.runOnContext(v -> {
			// A source bound to the caller's context, as any future made on it is, and not a promise.
			Promise<String> producer = ((ContextInternal) caller).promise();
			ContextualFuture<String> f = ContextualFuture.of(producer.future().map(r -> r));

			// The composed step finishes on another context - another component's, say - and the stage after
			// it still runs on the caller's: the Vert.x contract that keeps a call on its caller's context.
			f.thenCompose(r -> {
				Promise<String> elsewhere = ((ContextInternal) other).promise();
				other.runOnContext(x -> elsewhere.complete(r + " and back"));
				return ContextualFuture.of(elsewhere.future().map(x -> x));
			}).thenApply(r -> {
				testContext.verify(() -> assertSame(caller, Vertx.currentContext(),
						"the stage after the composed step runs on the caller's context"));
				return r;
			}).whenComplete((r, e) -> testContext.verify(() -> {
				assertEquals("there and back", r);
				testContext.completeNow();
			}));

			producer.complete("there");
		});
	}
}
