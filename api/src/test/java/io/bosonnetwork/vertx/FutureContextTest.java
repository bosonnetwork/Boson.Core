/*
 * Copyright (c) 2023 -      bosonnetwork.io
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

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.internal.VertxInternal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the Vert.x completion-context contract that cross-context handoffs depend on.
 * <p>
 * When a promise created on verticle A is completed from verticle B's context, where the
 * {@code onComplete} handler runs depends entirely on how the promise was created:
 * </p>
 * <ul>
 *   <li>a bare {@link Promise#promise()} carries no context, so the handler runs inline on
 *       B's event loop - work intended for A silently leaks onto a foreign event loop;</li>
 *   <li>a context-bound promise ({@link BosonVerticle#promise()}) dispatches the handler back
 *       onto A's context, which is almost always what the caller intends.</li>
 * </ul>
 * <p>
 * This is third-party behavior we rely on rather than behavior we implement, so it is pinned
 * here: if a Vert.x upgrade changes it, these tests fail instead of the DHT quietly walking a
 * sibling's single-threaded routing table from the wrong event loop.
 * </p>
 */
@ExtendWith(VertxExtension.class)
public class FutureContextTest {
	/**
	 * A minimal verticle that exposes its own context and its context-bound promise factory.
	 */
	private static class TestVerticle extends BosonVerticle {
		@Override
		protected Future<Void> deploy() {
			return Future.succeededFuture();
		}

		@Override
		protected Future<Void> undeploy() {
			return Future.succeededFuture();
		}

		Context context() {
			return vertxContext;
		}

		<T> Promise<T> boundPromise() {
			return promise();
		}

		<T> Future<T> ownContext(Callable<Future<T>> work) {
			return callOnContext(work);
		}
	}

	/**
	 * Creates a promise on verticle A, completes it from verticle B's context, and asserts which
	 * context the completion handler ran on.
	 *
	 * @param vertx           the Vert.x instance.
	 * @param testContext     the test context.
	 * @param promiseFactory  builds the promise under test, given verticle A.
	 * @param expectRunOnA    true if the handler is expected on A's context, false for B's.
	 */
	private void assertCompletionContext(Vertx vertx, VertxTestContext testContext,
			Function<TestVerticle, Promise<String>> promiseFactory, boolean expectRunOnA) {
		TestVerticle a = new TestVerticle();
		TestVerticle b = new TestVerticle();

		// Deploy sequentially: both contexts must exist before the handoff is set up.
		vertx.deployVerticle(a)
				.compose(unused -> vertx.deployVerticle(b))
				.onFailure(testContext::failNow)
				.onSuccess(unused -> a.context().runOnContext(v -> {
					Context contextA = a.context();
					Context contextB = b.context();

					testContext.verify(() -> {
						assertNotNull(contextA);
						assertNotNull(contextB);
						assertSame(contextA, Vertx.currentContext(), "setup must run on A");
					});

					Promise<String> promise = promiseFactory.apply(a);

					promise.future().onComplete(ar -> testContext.verify(() -> {
						assertSame(expectRunOnA ? contextA : contextB, Vertx.currentContext(),
								"completion handler ran on the wrong context");
						testContext.completeNow();
					}));

					// Complete from B's context - the whole point of the test.
					contextB.runOnContext(unused2 -> {
						testContext.verify(() -> assertSame(contextB, Vertx.currentContext()));
						promise.complete("done");
					});
				}));
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	void testFreePromiseCompletesOnCompletingContext(Vertx vertx, VertxTestContext testContext) {
		// A bare Promise.promise() has no context: the handler runs on whoever completes it.
		assertCompletionContext(vertx, testContext, a -> Promise.promise(), false);
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	void testBoundPromiseCompletesOnOwningContext(Vertx vertx, VertxTestContext testContext) {
		// BosonVerticle.promise() binds the promise to the verticle's own context.
		assertCompletionContext(vertx, testContext, TestVerticle::boundPromise, true);
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	void testOnCallerAnswersOnTheCallingContext(Vertx vertx, VertxTestContext testContext) {
		// An API's bare promise, completed on its own context (B), handed to a caller on A through
		// ContextualFuture.onCaller: the caller carries on on A.
		TestVerticle a = new TestVerticle();
		TestVerticle b = new TestVerticle();
		vertx.deployVerticle(a)
				.compose(unused -> vertx.deployVerticle(b))
				.onFailure(testContext::failNow)
				.onSuccess(unused -> a.context().runOnContext(v -> {
					Promise<String> api = Promise.promise();
					ContextualFuture.onCaller(api.future()).onComplete(ar -> testContext.verify(() -> {
						assertSame(a.context(), Vertx.currentContext(), "the caller carried on on the API's context");
						testContext.completeNow();
					}));
					b.context().runOnContext(unused2 -> api.complete("done"));
				}));
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	void testOnCallerAnswersACompletedFutureAtOnce(Vertx vertx, VertxTestContext testContext) {
		// A completed future of B's context (a cache entry B loaded), handed to a caller on A: the answer
		// is there at once, on A, without a round trip through B. Answers that took that trip only for
		// some entries let calls made in order finish out of order.
		TestVerticle a = new TestVerticle();
		TestVerticle b = new TestVerticle();
		vertx.deployVerticle(a)
				.compose(unused -> vertx.deployVerticle(b))
				.onFailure(testContext::failNow)
				.onSuccess(unused -> a.context().runOnContext(v -> {
					Future<String> loaded = ((ContextInternal) b.context()).succeededFuture("done");
					AtomicBoolean answered = new AtomicBoolean();
					ContextualFuture.onCaller(loaded).onComplete(ar -> answered.set(Vertx.currentContext() == a.context()));
					testContext.verify(() -> assertTrue(answered.get(), "the answer was not there at once, on the caller's context"));
					testContext.completeNow();
				}));
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	void testCallOnContextRunsThereAndAnswersOnTheCaller(Vertx vertx, VertxTestContext testContext) {
		// B calls a method of A: the work runs on A's context, the answer comes back on B's.
		TestVerticle a = new TestVerticle();
		TestVerticle b = new TestVerticle();
		vertx.deployVerticle(a)
				.compose(unused -> vertx.deployVerticle(b))
				.onFailure(testContext::failNow)
				.onSuccess(unused -> b.context().runOnContext(v -> {
					a.ownContext(() -> {
						testContext.verify(() -> assertSame(a.context(), Vertx.currentContext(), "the work ran off its verticle's context"));
						return Future.succeededFuture("done");
					}).onComplete(ar -> testContext.verify(() -> {
						assertSame(b.context(), Vertx.currentContext(), "the caller carried on on the callee's context");
						testContext.completeNow();
					}));
				}));
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@SuppressWarnings("deprecation")
	void testCallOnVertxThreadMovesWorkOffAPlainThread(Vertx vertx, VertxTestContext testContext) {
		// Called from a thread that is not Vert.x's (the test's own, standing in for Android's main
		// thread): the work starts on an event loop, and the answer comes back on that context.
		Thread caller = Thread.currentThread();
		Context[] ran = new Context[1];
		ContextualFuture.callOnVertxThread(vertx, () -> {
			ran[0] = Vertx.currentContext();
			testContext.verify(() -> {
				assertNotNull(ran[0], "the work did not run on a Vert.x context");
				assertTrue(Context.isOnEventLoopThread(), "the work did not run on an event loop");
				assertTrue(Thread.currentThread() != caller, "the work ran on the calling thread");
			});
			return Future.succeededFuture("done");
		}).onComplete(ar -> testContext.verify(() -> {
			assertSame(ran[0], Vertx.currentContext(), "the answer came back off the work's context");
			testContext.completeNow();
		}));
	}

	@Test
	@Timeout(value = 30, unit = TimeUnit.SECONDS)
	@SuppressWarnings("deprecation")
	void testCallOnVertxThreadRunsAtOnceOnAVertxThread(Vertx vertx, VertxTestContext testContext) {
		// Already on a Vert.x thread: the work runs right there, before the call returns.
		Context context = vertx.getOrCreateContext();
		context.runOnContext(v -> {
			AtomicBoolean ran = new AtomicBoolean();
			Thread caller = Thread.currentThread();
			ContextualFuture.callOnVertxThread(vertx, () -> {
				testContext.verify(() -> assertSame(caller, Thread.currentThread(), "the work moved off the caller's thread"));
				ran.set(true);
				return Future.succeededFuture("done");
			});
			testContext.verify(() -> assertTrue(ran.get(), "the work did not run before the call returned"));
			testContext.completeNow();
		});
	}

	@Test
	@SuppressWarnings("deprecation")
	void inlineCallsKeepTheCallerWhenTheResultIsForeign(Vertx vertx) throws Exception {
		var caller = ((VertxInternal) vertx).createEventLoopContext();
		var other = ((VertxInternal) vertx).createEventLoopContext();
		var result = new CompletableFuture<Void>();
		caller.runOnContext(v -> {
			Promise<String> bare = Promise.promise();
			Promise<String> foreign = other.promise();
			var first = ContextualFuture.callOnContext(caller, bare::future)
					.map(value -> caller.isRunningOnContext());
			var second = ContextualFuture.callOnVertxThread(vertx, foreign::future)
					.map(value -> caller.isRunningOnContext());
			Future.all(first, second).onComplete(ar -> {
				if (ar.failed())
					result.completeExceptionally(ar.cause());
				else if (first.result() && second.result())
					result.complete(null);
				else
					result.completeExceptionally(new AssertionError("Inline call resumed off its caller's context"));
			});
			other.runOnContext(x -> {
				bare.complete("one");
				foreign.complete("two");
			});
		});
		result.get(5, TimeUnit.SECONDS);
	}
}
