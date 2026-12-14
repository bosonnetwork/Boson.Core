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

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Timer;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.internal.FutureInternal;
import io.vertx.core.internal.VertxInternal;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.NullUnmarked;
import org.jspecify.annotations.Nullable;

/**
 * Composable Vert.x event-loop context helper for components that confine internal mutable state,
 * promises, futures, and timers to a single Vert.x event-loop {@link Context} without extending
 * {@link BosonVerticle} or leaking Vert.x internals onto public class hierarchies.
 *
 * <p>Unlike {@link BosonVerticle}, a {@code VertxContext} created via {@link #ofNew(Vertx)} or
 * {@link #ofCurrentOrNew(Vertx)} is not a deployed verticle: its underlying context shares the
 * owning {@link Vertx} instance's close lifecycle rather than a deployment-scoped close hook.
 * Owning components are therefore responsible for tracking and cancelling timers and closing
 * resources explicitly in their own {@code stop()}/{@code close()} lifecycle.
 *
 * <h2>Dispatch semantics</h2>
 * <ul>
 *   <li>{@link #run(Runnable)} and {@link #call(Callable)} run synchronously inline when
 *       {@link #isRunningOnContext()} is {@code true} (on this root context and its event-loop
 *       thread, never inline on a worker thread or duplicated context), and enqueue on the event
 *       loop otherwise.</li>
 *   <li>{@link #defer(Runnable)} always enqueues on the event loop for a later tick, even when
 *       already running on this context (useful for breaking re-entrancy or stack recursion).</li>
 *   <li>{@link #call(Callable)}, {@link #onContext(Future)}, and {@link #toFuture(CompletionStage)}
 *       always return a Vert.x {@link Future} bound to <em>this</em> context for internal
 *       composition. Public client boundaries should wrap the result with
 *       {@link ContextualFuture#ofCaller(Future)} so callers resume on their own context.</li>
 *   <li>For stateless operations that only need to move off non-Vert.x threads (for example to
 *       avoid blocking DNS lookups on Android's main thread) while preserving the caller's existing
 *       context when already on {@link Vertx}, use the static
 *       {@link #onVertxThread(Vertx, Callable)} helper.</li>
 * </ul>
 */
public final class VertxContext {
	private final ContextInternal context;
	private final Vertx vertx;

	private VertxContext(ContextInternal context) {
		this.context = context;
		this.vertx = context.owner();
	}

	/**
	 * Creates a helper bound to an explicit Vert.x event-loop context.
	 *
	 * <p>If {@code context} is a duplicated context, it is unwrapped to its underlying root
	 * event-loop context so long-lived component state never retains request-local context data.
	 *
	 * @param context an event-loop Vert.x context
	 * @return a helper bound to {@code context} (or its unwrapped root context)
	 * @throws NullPointerException     if {@code context} is {@code null}
	 * @throws IllegalArgumentException if {@code context} is not a supported event-loop context
	 */
	public static VertxContext of(Context context) {
		Objects.requireNonNull(context, "context");
		if (!(context instanceof ContextInternal internal)) {
			throw new IllegalArgumentException("Unsupported Vert.x Context implementation: " + context.getClass().getName());
		}
		ContextInternal root = internal.unwrap();
		if (!root.isEventLoopContext()) {
			throw new IllegalArgumentException("VertxContext requires an event-loop context");
		}
		return new VertxContext(root);
	}

	/**
	 * Creates a helper bound to a fresh dedicated event-loop context from {@code vertx}.
	 *
	 * @param vertx the Vert.x runtime
	 * @return a helper bound to a new event-loop context
	 * @throws NullPointerException     if {@code vertx} is {@code null}
	 * @throws IllegalArgumentException if {@code vertx} is not a supported {@link Vertx} implementation
	 */
	public static VertxContext ofNew(Vertx vertx) {
		Objects.requireNonNull(vertx, "vertx");
		if (!(vertx instanceof VertxInternal internal)) {
			throw new IllegalArgumentException("Unsupported Vert.x implementation: " + vertx.getClass().getName());
		}
		return new VertxContext(internal.createEventLoopContext());
	}

	/**
	 * Creates a helper bound to the calling thread's current root event-loop context when it
	 * belongs to {@code vertx}, or a fresh event-loop context otherwise.
	 *
	 * <p>Duplicated contexts (such as per-request Vert.x Web contexts), worker contexts, foreign
	 * {@link Vertx} contexts, and plain non-Vert.x threads all receive a fresh event-loop context.
	 * On non-Vert.x threads this avoids {@link Vertx#getOrCreateContext()}'s sticky event-loop
	 * aliasing.
	 *
	 * @param vertx the Vert.x runtime
	 * @return a helper bound to the current root event-loop context or a new one
	 * @throws NullPointerException     if {@code vertx} is {@code null}
	 * @throws IllegalArgumentException if {@code vertx} is not a supported {@link Vertx} implementation
	 */
	public static VertxContext ofCurrentOrNew(Vertx vertx) {
		Objects.requireNonNull(vertx, "vertx");
		Context current = Vertx.currentContext();
		if (current instanceof ContextInternal internal
				&& !internal.isDuplicate()
				&& internal.isEventLoopContext()
				&& internal.owner() == vertx) {
			return new VertxContext(internal);
		}
		return ofNew(vertx);
	}

	/**
	 * Runs asynchronous work on a Vert.x thread of {@code vertx}: synchronously inline when the
	 * calling thread already runs on a {@link Context} belonging to {@code vertx}, or dispatched
	 * onto an event-loop context of {@code vertx} otherwise.
	 *
	 * <p>Vert.x 5.1 resolves a request's host on the thread that issues the request. When the JDK
	 * resolver is used (for example under {@code vertx.disableDnsResolver} on Android), that lookup
	 * blocks and Android's main thread rejects it with {@code NetworkOnMainThreadException}. Running
	 * stateless operations through this method moves off non-Vert.x threads onto an event loop while
	 * preserving the caller's existing context (including duplicated or worker contexts) when already
	 * on {@code vertx}.
	 *
	 * <p>The returned {@link Future} completes on the caller's {@link Context} when the caller has
	 * one (even when {@code work} returns a bare or foreign-context future, or when the caller runs
	 * on a different {@link Vertx} instance), or on the event-loop context that ran {@code work} when
	 * called from a non-Vert.x thread. Any synchronous exception thrown by {@code work} or a
	 * {@code null} return value is translated into a failed future.
	 *
	 * @param vertx the Vert.x runtime that should execute {@code work}
	 * @param work  the asynchronous work to run on a Vert.x thread
	 * @param <T>   the result type
	 * @return a future carrying the outcome of {@code work}, completed on the caller's context when
	 *         available or on {@code vertx}'s event-loop context otherwise
	 * @throws NullPointerException     if {@code vertx} or {@code work} is {@code null}
	 * @throws IllegalArgumentException if {@code vertx} is not a supported {@link Vertx} implementation
	 */
	// Annotated @NullUnmarked on generic bridge methods (with explicit @NonNull on non-type-variable
	// parameters/returns) so downstream @NullMarked modules compiled under JDK 17 + NullAway can
	// instantiate T with @Nullable types (JDK-8225377 drops METHOD_TYPE_PARAMETER_BOUND annotations
	// when reading bytecode from another module).
	@NullUnmarked
	public static <T> @NonNull Future<T> onVertxThread(@NonNull Vertx vertx, @NonNull Callable<Future<T>> work) {
		Objects.requireNonNull(vertx, "vertx");
		Objects.requireNonNull(work, "work");
		Context current = Vertx.currentContext();
		if (current instanceof ContextInternal caller && caller.owner() == vertx) {
			try {
				Future<T> result = Objects.requireNonNull(work.call(), "work returned null");
				return ContextualFuture.onCaller(result);
			} catch (Throwable t) {
				return caller.failedFuture(t);
			}
		}
		if (!(vertx instanceof VertxInternal internal)) {
			throw new IllegalArgumentException("Unsupported Vert.x implementation: " + vertx.getClass().getName());
		}
		ContextInternal target = internal.createEventLoopContext();
		Promise<T> promise = target.promise();
		target.runOnContext(v -> {
			try {
				Future<T> result = Objects.requireNonNull(work.call(), "work returned null");
				result.onComplete(ar -> {
					if (ar.succeeded()) {
						promise.tryComplete(ar.result());
					} else {
						Throwable cause = ar.cause();
						promise.tryFail(cause != null ? cause : new RuntimeException("Operation failed"));
					}
				});
			} catch (Throwable t) {
				promise.tryFail(t);
			}
		});
		return ContextualFuture.onCaller(promise.future());
	}

	/**
	 * Returns the underlying Vert.x event-loop context.
	 *
	 * @return the bound Vert.x context
	 */
	public Context context() {
		return context;
	}

	/**
	 * Returns the {@link Vertx} instance owning this context.
	 *
	 * @return the owning Vert.x runtime
	 */
	public Vertx vertx() {
		return vertx;
	}

	/**
	 * Returns {@code true} if the current thread is executing directly on this root context's
	 * event-loop thread.
	 *
	 * <p>Returns {@code false} on worker threads (including inside {@link #executeBlocking(Callable)},
	 * even though the worker thread carries this context), on duplicated contexts, on other event
	 * loops, and on non-Vert.x threads.
	 *
	 * @return {@code true} if currently running on this context's event loop
	 */
	public boolean isRunningOnContext() {
		return context.isRunningOnContext();
	}

	/**
	 * Creates a {@link Promise} bound to this context.
	 *
	 * @param <T> the promise result type
	 * @return a context-bound promise
	 */
	@NullUnmarked
	public <T> @NonNull Promise<T> promise() {
		return context.promise();
	}

	/**
	 * Returns an already-succeeded {@code Void} future bound to this context.
	 *
	 * @return a succeeded future bound to this context
	 */
	public Future<Void> succeededFuture() {
		return context.succeededFuture();
	}

	/**
	 * Returns an already-succeeded future with the given result, bound to this context.
	 *
	 * @param result the result value
	 * @param <T>    the result type
	 * @return a succeeded future bound to this context
	 */
	@NullUnmarked
	public <T> @NonNull Future<T> succeededFuture(T result) {
		return context.succeededFuture(result);
	}

	/**
	 * Returns an already-failed future with the given cause, bound to this context.
	 *
	 * @param cause the failure cause
	 * @param <T>   the result type
	 * @return a failed future bound to this context
	 */
	@NullUnmarked
	public <T> @NonNull Future<T> failedFuture(@NonNull Throwable cause) {
		Objects.requireNonNull(cause, "cause");
		return context.failedFuture(cause);
	}

	/**
	 * Returns an already-failed future with the given error message, bound to this context.
	 *
	 * @param message the failure message
	 * @param <T>     the result type
	 * @return a failed future bound to this context
	 */
	@NullUnmarked
	public <T> @NonNull Future<T> failedFuture(@NonNull String message) {
		Objects.requireNonNull(message, "message");
		return context.failedFuture(message);
	}

	/**
	 * Returns a {@link Future} with the same outcome as {@code future} whose handlers always
	 * execute on this context.
	 *
	 * <p>If {@code future} is already bound to this context, it is returned directly. If it is
	 * already complete on another context (or unbound), a settled future bound to this context is
	 * returned without a round trip through the foreign context.
	 *
	 * @param future the source future
	 * @param <T>    the result type
	 * @return a future bound to this context
	 */
	@NullUnmarked
	public <T> @NonNull Future<T> onContext(@NonNull Future<T> future) {
		Objects.requireNonNull(future, "future");
		return onContext(context, future);
	}

	@NullUnmarked
	private static <T> @NonNull Future<T> onContext(ContextInternal context, @NonNull Future<T> future) {
		if (future instanceof FutureInternal<?> internal && internal.context() == context) {
			return future;
		}
		if (future.isComplete()) {
			if (future.succeeded()) {
				return context.succeededFuture(future.result());
			}
			Throwable cause = future.cause();
			return cause != null ? context.failedFuture(cause) : context.failedFuture("Operation failed");
		}
		Promise<T> promise = context.promise();
		future.onComplete(ar -> {
			if (ar.succeeded()) {
				promise.tryComplete(ar.result());
			} else {
				Throwable cause = ar.cause();
				promise.tryFail(cause != null ? cause : new RuntimeException("Operation failed"));
			}
		});
		return promise.future();
	}

	/**
	 * Converts an external {@link CompletionStage} into a Vert.x {@link Future} whose handlers
	 * always execute on this context.
	 *
	 * @param stage the source completion stage
	 * @param <T>   the result type
	 * @return a future bound to this context
	 */
	@NullUnmarked
	@SuppressWarnings("unchecked")
	public <T> @NonNull Future<T> toFuture(@NonNull CompletionStage<? extends T> stage) {
		Objects.requireNonNull(stage, "stage");
		if (stage instanceof ContextualFuture<?> cf) {
			return onContext((Future<T>) cf.future);
		}
		Promise<T> promise = context.promise();
		stage.whenComplete((value, err) -> {
			if (err != null) {
				promise.tryFail(err);
			} else {
				promise.tryComplete(value);
			}
		});
		return promise.future();
	}

	/**
	 * Runs {@code action} on this context: synchronously inline when {@link #isRunningOnContext()}
	 * is {@code true}, or enqueued onto this context's event loop otherwise.
	 *
	 * @param action the action to execute
	 */
	public void run(Runnable action) {
		Objects.requireNonNull(action, "action");
		if (context.isRunningOnContext()) {
			action.run();
		} else {
			context.runOnContext(v -> action.run());
		}
	}

	/**
	 * Always enqueues {@code action} onto this context's event loop for a later tick, even if the
	 * calling thread is already running on this context.
	 *
	 * @param action the action to enqueue
	 */
	public void defer(Runnable action) {
		Objects.requireNonNull(action, "action");
		context.runOnContext(v -> action.run());
	}

	/**
	 * Invokes {@code work} on this context (inline when {@link #isRunningOnContext()} is
	 * {@code true}, or enqueued onto this context otherwise) and returns a {@link Future} always
	 * bound to this context.
	 *
	 * <p>Any synchronous exception thrown by {@code work} (or a {@code null} return value) is
	 * translated into a failed future bound to this context.
	 *
	 * @param work the asynchronous work to start on this context
	 * @param <T>  the result type
	 * @return a future bound to this context carrying the outcome of {@code work}
	 */
	@NullUnmarked
	public <T> @NonNull Future<T> call(@NonNull Callable<Future<T>> work) {
		Objects.requireNonNull(work, "work");
		return call(context, work);
	}

	/**
	 * Invokes {@code work} on the given Vert.x {@code context} (inline when the current thread is
	 * already executing on {@code context}, or enqueued onto {@code context} otherwise) and returns
	 * a {@link Future} bound to {@code context}.
	 *
	 * <p>Any synchronous exception thrown by {@code work} (or a {@code null} return value) is
	 * translated into a failed future bound to {@code context}. If the caller must resume on its
	 * own context instead of {@code context}, wrap the returned future with
	 * {@link ContextualFuture#onCaller(Future)} or {@link ContextualFuture#ofCaller(Future)}.
	 *
	 * @param context the target Vert.x context that should execute {@code work}
	 * @param work    the asynchronous work to start on {@code context}
	 * @param <T>     the result type
	 * @return a future bound to {@code context} carrying the outcome of {@code work}
	 * @throws NullPointerException     if {@code context} or {@code work} is {@code null}
	 * @throws IllegalArgumentException if {@code context} is not a supported {@link Context} implementation
	 */
	@NullUnmarked
	public static <T> @NonNull Future<T> call(@NonNull Context context, @NonNull Callable<Future<T>> work) {
		Objects.requireNonNull(context, "context");
		Objects.requireNonNull(work, "work");
		if (!(context instanceof ContextInternal internal)) {
			throw new IllegalArgumentException("Unsupported Vert.x Context implementation: " + context.getClass().getName());
		}
		return call(internal, work);
	}

	@NullUnmarked
	private static <T> @NonNull Future<T> call(@NonNull ContextInternal context, @NonNull Callable<Future<T>> work) {
		if (context.isRunningOnContext()) {
			try {
				Future<T> result = Objects.requireNonNull(work.call(), "work returned null");
				return onContext(context, result);
			} catch (Throwable t) {
				return context.failedFuture(t);
			}
		}
		Promise<T> promise = context.promise();
		context.runOnContext(v -> {
			try {
				Future<T> result = Objects.requireNonNull(work.call(), "work returned null");
				result.onComplete(ar -> {
					if (ar.succeeded()) {
						promise.tryComplete(ar.result());
					} else {
						Throwable cause = ar.cause();
						promise.tryFail(cause != null ? cause : new RuntimeException("Operation failed"));
					}
				});
			} catch (Throwable t) {
				promise.tryFail(t);
			}
		});
		return promise.future();
	}

	/**
	 * Executes blocking code on Vert.x's worker pool, completing the returned {@link Future} on
	 * this context.
	 *
	 * @param blockingCodeHandler the blocking task
	 * @param ordered             if {@code true}, executions on this context are serialized in order;
	 *                            if {@code false}, executions may run concurrently
	 * @param <T>                 the result type
	 * @return a future completing on this context with the blocking task's outcome
	 */
	@NullUnmarked
	public <T> @NonNull Future<T> executeBlocking(@NonNull Callable<T> blockingCodeHandler, boolean ordered) {
		Objects.requireNonNull(blockingCodeHandler, "blockingCodeHandler");
		return context.executeBlocking(blockingCodeHandler, ordered);
	}

	/**
	 * Executes blocking code on Vert.x's worker pool (ordered relative to other ordered blocking
	 * calls on this context), completing the returned {@link Future} on this context.
	 *
	 * @param blockingCodeHandler the blocking task
	 * @param <T>                 the result type
	 * @return a future completing on this context with the blocking task's outcome
	 */
	@NullUnmarked
	public <T> @NonNull Future<T> executeBlocking(@NonNull Callable<T> blockingCodeHandler) {
		Objects.requireNonNull(blockingCodeHandler, "blockingCodeHandler");
		return context.executeBlocking(blockingCodeHandler);
	}

	/**
	 * Schedules a one-shot timer whose handler is guaranteed to run on this context.
	 *
	 * @param delay   delay in milliseconds (must be {@code >= 1})
	 * @param handler timer callback receiving the timer id
	 * @return the unique timer id
	 */
	public long setTimer(long delay, Handler<Long> handler) {
		Objects.requireNonNull(handler, "handler");
		return context.setTimer(delay, handler);
	}

	/**
	 * Schedules a periodic timer whose handler is guaranteed to run on this root context.
	 *
	 * @param delay   period in milliseconds (must be {@code >= 1})
	 * @param handler timer callback receiving the timer id
	 * @return the unique timer id
	 */
	public long setPeriodic(long delay, Handler<Long> handler) {
		Objects.requireNonNull(handler, "handler");
		// Vert.x 5 emits each periodic tick on a fresh duplicated context; re-emitting onto this
		// root context switches inline on the same event-loop thread without an extra queue hop.
		return context.setPeriodic(delay, id -> context.emit(id, handler));
	}

	/**
	 * Creates a one-shot {@link Timer} future bound to this context.
	 *
	 * @param delay delay duration (must be {@code >= 0})
	 * @param unit  delay time unit
	 * @return a cancellable {@link Timer} completing on this context
	 */
	public Timer timer(long delay, TimeUnit unit) {
		Objects.requireNonNull(unit, "unit");
		return context.timer(delay, unit);
	}

	/**
	 * Cancels a timer previously scheduled with {@link #setTimer(long, Handler)} or
	 * {@link #setPeriodic(long, Handler)}.
	 *
	 * @param timerId the timer id to cancel
	 * @return {@code true} if the timer was cancelled, {@code false} if it did not exist or had already fired
	 */
	public boolean cancelTimer(long timerId) {
		return vertx.cancelTimer(timerId);
	}

	@Override
	public boolean equals(@Nullable Object obj) {
		if (this == obj) {
			return true;
		}
		if (!(obj instanceof VertxContext other)) {
			return false;
		}
		return context == other.context;
	}

	@Override
	public int hashCode() {
		return System.identityHashCode(context);
	}

	@Override
	public String toString() {
		return "VertxContext[" + context + "]";
	}
}
