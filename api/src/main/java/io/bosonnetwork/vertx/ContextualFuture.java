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

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import io.vertx.core.AsyncResult;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Timer;
import io.vertx.core.Vertx;
import io.vertx.core.internal.ContextInternal;
import io.vertx.core.internal.FutureInternal;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.NullUnmarked;
import org.jspecify.annotations.Nullable;

/**
 * ContextualFuture is a {@link CompletableFuture}-compatible wrapper around Vert.x's {@link io.vertx.core.Future}.
 * <p>
 * It provides interoperability between the Vert.x asynchronous programming model and the Java
 * {@link CompletableFuture}/{@link CompletionStage} APIs. This allows developers to:
 * <ul>
 *   <li>Use familiar CompletableFuture-style composition methods with Vert.x futures</li>
 *   <li>Integrate Vert.x async results into standard Java concurrency flows</li>
 *   <li>Optionally use blocking-style methods (e.g., {@link #get()}) outside the Vert.x event loop</li>
 * </ul>
 *
 * <p>It honours the {@link CompletableFuture} contract for completing a future from outside:
 * {@link #complete(Object)}, {@link #completeExceptionally(Throwable)}, {@link #orTimeout(long, TimeUnit)},
 * {@link #completeOnTimeout(Object, long, TimeUnit)}, {@link #cancel(boolean)} and the {@code obtrude}
 * methods all act on this future, whatever produces its result. Completing it that way - a timeout, a
 * cancellation - does not stop the operation behind it; its result, when it comes, is ignored.
 * A cancelled dependent stage skips its action if it has yet to start. When cancellation propagates
 * from a source to a dependent stage, the dependent stage fails with a {@link CompletionException}.
 *
 * <p>Ordinary continuations run on the captured Vert.x context, including late registrations and
 * continuations after a composition. Default async actions run unordered on that context's Vert.x
 * worker pool unless the caller supplies an executor, and the next ordinary continuation returns to
 * the captured context. Blocking or long-running work should use an application executor.
 *
 * <p>A standalone future created with no Vert.x context available uses inline completion and Java's
 * default async executor.
 *
 * <p><strong>Note:</strong> Blocking methods like {@code get()} and {@code join()} must never be called on
 * Vert.x event loop or worker threads, as this will block the reactive runtime.
 *
 * @param <T> the result type
 */

@NullUnmarked
public class ContextualFuture<T> extends CompletableFuture<T> implements java.util.concurrent.Future<T>, CompletionStage<T> {
	// A pending result is always the future of a promise created here. Settled results can
	// be shared directly, since only obtrusion can change them and that replaces the field.
	volatile @NonNull Future<T> future;

	/**
	 * Wraps a Vert.x result on its own context, falling back to the calling context.
	 * @param source the Vert.x future to wrap
	 */
	private ContextualFuture(@NonNull Future<T> source) {
		this(source, sourceContext(source));
	}

	private ContextualFuture(Future<T> source, @Nullable Context context) {
		this.future = wrap(source, context);
		mirror();
	}

	// Internal promises already belong to this stage. Never pass a producer's promise here.
	private ContextualFuture(Promise<T> owned) {
		this.future = owned.future();
		mirror();
	}

	// Copies and minimal views can share a fixed result. Cancellation of the parent
	// becomes a dependent failure, as it does for a pending stage.
	private ContextualFuture(ContextualFuture<T> parent) {
		Future<T> source = parent.future;
		Context context = sourceContext(source);
		if (!source.isComplete())
			future = relay(source, promiseOn(context)).future();
		else if (source.cause() instanceof CancellationException)
			future = completedOn(context, null, dependentFailure(source.cause()));
		else
			future = onContext(source, context);
		mirror();
	}

	// Keep JDK consumers (including static CompletableFuture combinators) in sync.
	private void mirror() {
		Future<T> initial = future;
		if (initial.isComplete()) {
			mirror(initial);
			return;
		}
		initial.onComplete(this::mirror);
	}

	private void mirror(AsyncResult<T> result) {
		if (result.succeeded())
			super.complete(result.result());
		else
			super.completeExceptionally(result.cause());
	}

	private static @Nullable Context contextOf(Future<?> source) {
		return source instanceof FutureInternal<?> internal ? internal.context() : null;
	}

	private static @Nullable Context sourceContext(Future<?> source) {
		Context context = contextOf(source);
		return context != null ? context : Vertx.currentContext();
	}

	private static <U> Promise<U> promiseOn(@Nullable Context context) {
		return context != null ? ((ContextInternal) context).promise() : Promise.promise();
	}

	private static <U> Future<U> completedOn(@Nullable Context context, U value, @Nullable Throwable cause) {
		if (context == null)
			return cause == null ? Future.succeededFuture(value) : Future.failedFuture(cause);
		ContextInternal owner = (ContextInternal) context;
		return cause == null ? owner.succeededFuture(value) : owner.failedFuture(cause);
	}

	private static <U> Future<U> wrap(Future<U> source, @Nullable Context context) {
		if (source.isComplete()) {
			if (context == null || contextOf(source) == context)
				return source;
			return completedOn(context, source.result(), source.cause());
		}

		// Promise.future() can be the producer itself. A timeout or cancellation must
		// settle only the wrapper, even when both futures use the same context.
		Promise<U> result = promiseOn(context);
		source.onComplete(ar -> settle(result, ar.result(), ar.cause()));
		return result.future();
	}

	// Only for relaying outcomes into another promise. A settled cache entry or race winner
	// must not take a round trip via its loading context and be overtaken by a later result.
	private static <U> void observe(Future<U> source, Handler<AsyncResult<U>> relay) {
		if (source.isComplete())
			relay.handle(source);
		else
			source.onComplete(relay);
	}

	// Direct cancellation stores a bare CancellationException. Stage actions relay it as a failure.
	private static @Nullable Throwable dependentFailure(@Nullable Throwable cause) {
		return cause instanceof CancellationException ? new CompletionException(cause) : cause;
	}

	private static <U> void settle(Promise<U> target, U value, @Nullable Throwable cause) {
		if (cause == null)
			target.tryComplete(value);
		else
			target.tryFail(cause);
	}

	private static <U> Promise<U> relay(Future<U> source, Promise<U> target) {
		observe(source, ar -> settle(target, ar.result(), dependentFailure(ar.cause())));
		return target;
	}

	// The returned stage owns the result used to decide whether its action should run.
	private static <U> ContextualFuture<U> dependent(Future<?> source, Function<Future<U>, Future<U>> build) {
		Promise<U> result = promiseOn(sourceContext(source));
		return new ContextualFuture<>(relay(build.apply(result.future()), result));
	}

	private static <U> Future<U> runContinuation(Future<U> result, @Nullable Executor executor,
	                                             Supplier<Future<U>> action) {
		if (result.isComplete())
			return result;
		if (executor == null)
			return action.get();

		// A bare source can acquire a context when it completes. Return from the executor
		// to that context even when no context was available at registration time.
		Promise<U> running = promiseOn(Vertx.currentContext());
		executor.execute(() -> {
			try {
				// The executor may have queued the action before the caller cancelled its stage.
				Future<U> operation = result.isComplete() ? result : action.get();
				operation.onComplete(running);
			} catch (Throwable cause) {
				running.tryFail(cause);
			}
		});
		return running.future();
	}

	private static <S, U> ContextualFuture<U> composeStage(Future<S> source, @Nullable Executor executor,
	                                                        Function<? super S, Future<U>> action) {
		return dependent(source, result -> source.compose(value -> runContinuation(result, executor, () -> action.apply(value))));
	}

	private static <S, U> ContextualFuture<U> mapStage(Future<S> source, @Nullable Executor executor,
	                                                    Function<? super S, ? extends U> action) {
		return composeStage(source, executor, value -> Future.succeededFuture(action.apply(value)));
	}

	private static <S, U> ContextualFuture<U> handleStage(Future<S> source, @Nullable Executor executor,
	                                                        Function<AsyncResult<S>, Future<U>> action) {
		return dependent(source, result -> source.transform(ar -> runContinuation(result, executor, () -> action.apply(ar))));
	}

	private static <U> ContextualFuture<U> recoverStage(Future<U> source, @Nullable Executor executor,
	                                                      Function<Throwable, Future<U>> action) {
		return dependent(source, result -> source.recover(cause -> runContinuation(result, executor, () -> action.apply(cause))));
	}

	/**
	 * Converts a {@link CompletionStage} into a Vert.x {@link Future}.
	 * If the stage is already a {@link ContextualFuture}, its underlying Vert.x {@link Future}
	 * is returned directly without an intermediate bridge.
	 *
	 * @param stage the completion stage to convert
	 * @param <U>   the result type
	 * @return a Vert.x {@link Future} completing with the same outcome as {@code stage}
	 */
	@SuppressWarnings("unchecked")
	public static <U> @NonNull Future<U> toVertxFuture(@NonNull CompletionStage<? extends U> stage) {
		Objects.requireNonNull(stage, "stage");
		if (stage instanceof ContextualFuture<?> cf)
			return (Future<U>) cf.future;
		Context caller = Vertx.currentContext();
		return (Future<U>) (caller == null ? Future.fromCompletionStage(stage) : Future.fromCompletionStage(stage, caller));
	}

	/**
	 * Creates a ContextualFuture wrapper around an existing Vert.x Future.
	 *
	 * @param future the Vert.x Future
	 * @param <T>    the type of the ContextualFuture result
	 * @return a new ContextualFuture wrapping the given future
	 */
	public static <T> @NonNull ContextualFuture<T> of(@NonNull Future<T> future) {
		return new ContextualFuture<>(future);
	}

	/**
	 * Creates a ContextualFuture wrapper around an existing Vert.x Promise.
	 *
	 * @param promise the Vert.x Promise
	 * @param <T>     the type of the ContextualFuture result
	 * @return a new ContextualFuture wrapping the given promise
	 */
	public static <T> @NonNull ContextualFuture<T> of(@NonNull Promise<T> promise) {
		return new ContextualFuture<>(promise.future());
	}

	/**
	 * Converts a {@link CompletableFuture} into a {@link ContextualFuture}.
	 * If the provided {@link CompletableFuture} is already an instance of {@link ContextualFuture},
	 * it is directly returned after being cast to the appropriate type.
	 * Otherwise, a new {@link ContextualFuture} is created.
	 *
	 * @param <T>    the type of the result in the future
	 * @param future the {@link CompletableFuture} to be converted
	 * @return a {@link ContextualFuture} representing the same computation or result as the provided {@link CompletableFuture}
	 */
	@SuppressWarnings("unchecked")
	public static <T> @NonNull ContextualFuture<T> of(@NonNull CompletableFuture<T> future) {
		if (future instanceof ContextualFuture<?> vf)
			return (ContextualFuture<T>) vf;

		Promise<T> promise = promiseOn(Vertx.currentContext());
		future.whenComplete((value, cause) -> settle(promise, value, cause));
		return new ContextualFuture<>(promise);
	}

	/**
	 * The same result, completed on the calling thread's Vert.x context rather than the future's own.
	 * <p>
	 * For an API whose work runs on a context of its own (a DHT node's, a Director's), called from another
	 * (a service's): a future of that API's context runs its caller's continuation on the API's event loop,
	 * beside the caller's own, and the caller's state is then touched from two threads. An HTTP service
	 * that resumed a request there lost the request's body: it was delivered on the request's event loop
	 * before the body handler, reached on the other thread, was there to take it.
	 *
	 * @param future the API's future
	 * @param <T>    the result type
	 * @return a future of the caller's context, or the same future when the caller has no context
	 */
	public static <T> @NonNull Future<T> onCaller(@NonNull Future<T> future) {
		return onContext(future, Vertx.currentContext());
	}

	private static <U> Future<U> onContext(Future<U> source, @Nullable Context context) {
		if (context == null || contextOf(source) == context)
			return source;
		return wrap(source, context);
	}

	/**
	 * Wraps a Vert.x Future completed on the calling thread's Vert.x context: see {@link #onCaller(Future)}.
	 *
	 * @param future the API's future
	 * @param <T>    the result type
	 * @return a ContextualFuture of the caller's context
	 */
	public static <T> @NonNull ContextualFuture<T> ofCaller(@NonNull Future<T> future) {
		return ofCaller((Context) null, future);
	}

	/**
	 * Wraps a Vert.x Promise completed on the calling thread's Vert.x context: see {@link #onCaller(Future)}.
	 *
	 * @param promise the API's promise
	 * @param <T>     the result type
	 * @return a ContextualFuture of the caller's context
	 */
	public static <T> @NonNull ContextualFuture<T> ofCaller(@NonNull Promise<T> promise) {
		return ofCaller(promise.future());
	}

	/**
	 * Answers on the caller's context when available, otherwise preserving the source's context and
	 * falling back to {@code fallback} only when neither the caller nor the source has a Vert.x context.
	 *
	 * @param fallback the fallback context when neither caller nor source is bound, if available
	 * @param source   the result of the operation
	 * @param <T>      the result type
	 * @return a future isolated from the producer
	 */
	public static <T> @NonNull ContextualFuture<T> ofCaller(@Nullable Context fallback, @NonNull Future<T> source) {
		Context context = Vertx.currentContext();
		if (context == null)
			context = contextOf(source);
		return new ContextualFuture<>(source, context != null ? context : fallback);
	}

	/**
	 * Uses the component's runtime when neither the caller nor the source has a Vert.x context.
	 *
	 * @param vertx  the existing runtime of the component
	 * @param source the result of the operation
	 * @param <T>    the result type
	 * @return a future bound to a Vert.x context
	 */
	public static <T> @NonNull ContextualFuture<T> ofCaller(@NonNull Vertx vertx, @NonNull Future<T> source) {
		Context context = Vertx.currentContext();
		if (context == null)
			context = contextOf(source);
		return new ContextualFuture<>(source, context != null ? context : vertx.getOrCreateContext());
	}

	/**
	 * Runs work on the given context, the one that owns the state the work touches, and answers on the
	 * calling thread's context (see {@link #onCaller(Future)}). Already on that context, the work runs at
	 * once.
	 *
	 * @param context the context that owns the state
	 * @param work    the work, started on that context
	 * @param <T>     the result type
	 * @return the work's result, completed on the caller's context
	 */
	public static <T> @NonNull Future<T> callOnContext(@NonNull Context context, @NonNull Supplier<Future<T>> work) {
		ContextInternal own = (ContextInternal) context;
		if (own.isRunningOnContext())
			return onCaller(work.get());

		Promise<T> promise = own.promise();
		own.runOnContext(v -> {
			try {
				work.get().onComplete(ar -> settle(promise, ar.result(), ar.cause()));
			} catch (Throwable t) {
				promise.tryFail(t);
			}
		});
		return onCaller(promise.future());
	}

	/**
	 * Runs work that starts network I/O on a Vert.x thread: at once when the caller is on one, and
	 * otherwise on an event-loop context of {@code vertx}.
	 * <p>
	 * Vert.x 5.1 looks a request's host up on the thread that issues the request. With the JDK resolver,
	 * which the {@code vertx.disableDnsResolver} property selects and Android apps need, that lookup
	 * blocks, and on Android's main thread it is refused (NetworkOnMainThreadException). Issued from an
	 * event loop, the lookup happens there, as it did in Vert.x 5.0.
	 *
	 * @param vertx the Vert.x instance the work runs on
	 * @param work  the work, started on a Vert.x thread
	 * @param <T>   the result type
	 * @return the work's result, completed on the caller's context, or on the event loop context the work
	 *         ran on when the caller has none
	 * @deprecated Use {@link VertxContext#onVertxThread(Vertx, java.util.concurrent.Callable)} instead.
	 */
	@Deprecated
	public static <T> @NonNull Future<T> callOnVertxThread(@NonNull Vertx vertx, @NonNull Supplier<Future<T>> work) {
		Objects.requireNonNull(work, "work");
		return VertxContext.onVertxThread(vertx, work::get);
	}

	/**
	 * Creates a failed ContextualFuture from a Throwable.
	 *
	 * @param cause the cause of the failure
	 * @param <U>   the type of the ContextualFuture Future result
	 * @return a new ContextualFuture with a failure cause
	 */
	public static <U> @NonNull ContextualFuture<U> failedFuture(@NonNull Throwable cause) {
		ContextInternal context = (ContextInternal) Vertx.currentContext();
		return new ContextualFuture<>(context == null ? Future.failedFuture(cause) : context.failedFuture(cause));
	}

	/**
	 * Creates a failed ContextualFuture from an error message.
	 *
	 * @param cause the error message of the failure
	 * @param <U>   the type of the ContextualFuture Future result
	 * @return a new ContextualFuture with a failure cause as a String.
	 */
	public static <U> @NonNull ContextualFuture<U> failedFuture(@NonNull String cause) {
		ContextInternal context = (ContextInternal) Vertx.currentContext();
		return new ContextualFuture<>(context == null ? Future.failedFuture(cause) : context.failedFuture(cause));
	}

	/**
	 * Creates a successfully completed ContextualFuture with a {@code null} result.
	 *
	 * @param <U> the type of the ContextualFuture Future result
	 * @return a new ContextualFuture with a {@code null} result.
	 */
	public static <U> @NonNull ContextualFuture<U> succeededFuture() {
		return succeededFuture(null);
	}

	/**
	 * Creates a successfully completed ContextualFuture with the given result.
	 *
	 * @param result the result of the future
	 * @param <U>    the type of the ContextualFuture Future result
	 * @return a new ContextualFuture with the given result
	 */
	public static <U> @NonNull ContextualFuture<U> succeededFuture(U result) {
		return new ContextualFuture<>(completedOn(Vertx.currentContext(), result, null));
	}

	// A composite has no Vert.x context, even if all its inputs have one. A static combinator
	// uses the calling context, then the first bound input if called from plain Java.
	private static @Nullable Context compositeContext(List<Future<?>> inputs) {
		Context context = Vertx.currentContext();
		if (context != null)
			return context;
		return inputs.stream().map(ContextualFuture::contextOf).filter(Objects::nonNull).findFirst().orElse(null);
	}

	/**
	 * Returns a new ContextualFuture that is completed when all the given futures complete,
	 * failing if any of them failed.
	 *
	 * @param futures the futures to wait for
	 * @return a new ContextualFuture that is completed when all the given futures complete
	 */
	public static @NonNull ContextualFuture<Void> allOf(@NonNull ContextualFuture<?>... futures) {
		return allOf(Arrays.asList(futures));
	}

	/**
	 * Returns a new ContextualFuture that is completed when all the given futures complete,
	 * failing if any of them failed.
	 *
	 * @param futures the collection of futures to wait for
	 * @return a new ContextualFuture that is completed when all the given futures complete
	 */
	public static @NonNull ContextualFuture<Void> allOf(@NonNull Collection<ContextualFuture<?>> futures) {
		List<Future<?>> inputs = futures.stream().<Future<?>>map(f -> f.future)
				.collect(Collectors.toUnmodifiableList());
		Promise<Void> result = promiseOn(compositeContext(inputs));
		Future.join(inputs).onComplete(ar -> settle(result, null, dependentFailure(ar.cause())));
		return new ContextualFuture<>(result);
	}

	/**
	 * Returns a new ContextualFuture that is completed when any of the given futures succeed,
	 * or fails once all of them fail.
	 *
	 * @param futures the futures to wait for
	 * @return a new ContextualFuture that is completed when any of the given futures succeed
	 */
	public static @NonNull ContextualFuture<Void> anyOf(@NonNull ContextualFuture<?>... futures) {
		return anyOf(Arrays.asList(futures));
	}

	/**
	 * Returns a new ContextualFuture that is completed when any of the given futures succeed,
	 * or fails once all of them fail.
	 *
	 * @param futures the collection of futures to wait for
	 * @return a new ContextualFuture that is completed when any of the given futures succeed
	 */
	public static @NonNull ContextualFuture<Void> anyOf(@NonNull Collection<ContextualFuture<?>> futures) {
		List<Future<?>> inputs = futures.stream().<Future<?>>map(f -> f.future)
				.collect(Collectors.toUnmodifiableList());
		Promise<Void> result = promiseOn(compositeContext(inputs));
		Future.any(inputs).onComplete(ar -> settle(result, null, dependentFailure(ar.cause())));
		return new ContextualFuture<>(result);
	}

	@Override
	public @NonNull Executor defaultExecutor() {
		Context captured = sourceContext(future);
		return task -> {
			Context context = captured != null ? captured : Vertx.currentContext();
			if (context == null) {
				super.defaultExecutor().execute(task);
				return;
			}
			// Unordered: CompletableFuture async stages have no cross-future serial ordering contract,
			// and ordered executeBlocking would head-of-line block unrelated user stages and internal
			// verticle blocking queues sharing the same context.
			context.executeBlocking(() -> {
				task.run();
				return null;
			}, false);
		};
	}

	@Override
	public <U> @NonNull ContextualFuture<U> thenApply(@NonNull Function<? super T, ? extends U> fn) {
		return mapStage(future, null, fn::apply);
	}

	@Override
	public <U> @NonNull ContextualFuture<U> thenApplyAsync(@NonNull Function<? super T, ? extends U> fn) {
		return thenApplyAsync(fn, defaultExecutor());
	}

	@Override
	public <U> @NonNull ContextualFuture<U> thenApplyAsync(@NonNull Function<? super T, ? extends U> fn, @NonNull Executor executor) {
		return mapStage(future, Objects.requireNonNull(executor), fn::apply);
	}

	@Override
	public @NonNull ContextualFuture<Void> thenAccept(@NonNull Consumer<? super T> action) {
		return thenApply(t -> {
			action.accept(t);
			return null;
		});
	}

	@Override
	public @NonNull ContextualFuture<Void> thenAcceptAsync(@NonNull Consumer<? super T> action) {
		return thenAcceptAsync(action, defaultExecutor());
	}

	@Override
	public @NonNull ContextualFuture<Void> thenAcceptAsync(@NonNull Consumer<? super T> action, @NonNull Executor executor) {
		return thenApplyAsync(t -> {
			action.accept(t);
			return null;
		}, executor);
	}

	@Override
	public @NonNull ContextualFuture<Void> thenRun(@NonNull Runnable action) {
		return thenApply(t -> {
			action.run();
			return null;
		});
	}

	@Override
	public @NonNull ContextualFuture<Void> thenRunAsync(@NonNull Runnable action) {
		return thenRunAsync(action, defaultExecutor());
	}

	@Override
	public @NonNull ContextualFuture<Void> thenRunAsync(@NonNull Runnable action, @NonNull Executor executor) {
		return thenApplyAsync(t -> {
			action.run();
			return null;
		}, executor);
	}

	@Override
	public <U, V> @NonNull ContextualFuture<V> thenCombine(@NonNull CompletionStage<? extends U> other,
	                                                       @NonNull BiFunction<? super T, ? super U, ? extends V> fn) {
		Future<T> source = future;
		Future<? extends U> otherFuture = toVertxFuture(other);
		return mapStage(onContext(Future.join(source, otherFuture), sourceContext(source)), null,
				ignored -> fn.apply(source.result(), otherFuture.result()));
	}

	@Override
	public <U, V> @NonNull ContextualFuture<V> thenCombineAsync(@NonNull CompletionStage<? extends U> other,
	                                                            @NonNull BiFunction<? super T, ? super U, ? extends V> fn) {
		return thenCombineAsync(other, fn, defaultExecutor());
	}

	@Override
	public <U, V> @NonNull ContextualFuture<V> thenCombineAsync(@NonNull CompletionStage<? extends U> other,
	                                                            @NonNull BiFunction<? super T, ? super U, ? extends V> fn,
	                                                            @NonNull Executor executor) {
		Future<T> source = future;
		Future<? extends U> otherFuture = toVertxFuture(other);
		return mapStage(onContext(Future.join(source, otherFuture), sourceContext(source)),
				Objects.requireNonNull(executor), ignored -> fn.apply(source.result(), otherFuture.result()));
	}

	@Override
	public <U> @NonNull ContextualFuture<Void> thenAcceptBoth(@NonNull CompletionStage<? extends U> other,
	                                                          @NonNull BiConsumer<? super T, ? super U> action) {
		return thenCombine(other, (t, u) -> {
			action.accept(t, u);
			return null;
		});
	}

	@Override
	public <U> @NonNull ContextualFuture<Void> thenAcceptBothAsync(@NonNull CompletionStage<? extends U> other,
	                                                               @NonNull BiConsumer<? super T, ? super U> action) {
		return thenAcceptBothAsync(other, action, defaultExecutor());
	}

	@Override
	public <U> @NonNull ContextualFuture<Void> thenAcceptBothAsync(@NonNull CompletionStage<? extends U> other,
	                                                               @NonNull BiConsumer<? super T, ? super U> action,
	                                                               @NonNull Executor executor) {
		return thenCombineAsync(other, (t, u) -> {
			action.accept(t, u);
			return null;
		}, executor);
	}

	@Override
	public @NonNull ContextualFuture<Void> runAfterBoth(@NonNull CompletionStage<?> other, @NonNull Runnable action) {
		return thenCombine(other, (first, second) -> {
			action.run();
			return null;
		});
	}

	@Override
	public @NonNull ContextualFuture<Void> runAfterBothAsync(@NonNull CompletionStage<?> other, @NonNull Runnable action) {
		return runAfterBothAsync(other, action, defaultExecutor());
	}

	@Override
	public @NonNull ContextualFuture<Void> runAfterBothAsync(@NonNull CompletionStage<?> other, @NonNull Runnable action,
	                                                         @NonNull Executor executor) {
		return thenCombineAsync(other, (first, second) -> {
			action.run();
			return null;
		}, executor);
	}

	/**
	 * Completes with the outcome of whichever of {@code this}/{@code other} settles first - normally
	 * <em>or</em> exceptionally - matching {@link CompletableFuture}'s "either" semantics. (Note this
	 * differs from {@link Future#any} which waits for the first <em>success</em>.)
	 */
	private @NonNull Future<T> either(@NonNull Future<? extends T> other) {
		Future<T> source = future;
		Promise<T> settled = promiseOn(sourceContext(source));
		observe(source, ar -> settle(settled, ar.result(), ar.cause()));
		if (!settled.future().isComplete())
			observe(other, ar -> settle(settled, ar.result(), ar.cause()));
		return settled.future();
	}

	private static Future<Void> eitherSettled(Future<?> source, Future<?> other) {
		Promise<Void> settled = promiseOn(sourceContext(source));
		observe(source, ar -> settle(settled, null, ar.cause()));
		if (!settled.future().isComplete())
			observe(other, ar -> settle(settled, null, ar.cause()));
		return settled.future();
	}

	@Override
	public <U> @NonNull ContextualFuture<U> applyToEither(@NonNull CompletionStage<? extends T> other, @NonNull Function<? super T, U> fn) {
		Future<? extends T> otherFuture = toVertxFuture(other);
		return mapStage(either(otherFuture), null, fn::apply);
	}

	@Override
	public <U> @NonNull ContextualFuture<U> applyToEitherAsync(@NonNull CompletionStage<? extends T> other, @NonNull Function<? super T, U> fn) {
		return applyToEitherAsync(other, fn, defaultExecutor());
	}

	@Override
	public <U> @NonNull ContextualFuture<U> applyToEitherAsync(@NonNull CompletionStage<? extends T> other,
	                                                           @NonNull Function<? super T, U> fn, @NonNull Executor executor) {
		Future<? extends T> otherFuture = toVertxFuture(other);
		return mapStage(either(otherFuture), Objects.requireNonNull(executor), fn::apply);
	}

	@Override
	public @NonNull ContextualFuture<Void> acceptEither(@NonNull CompletionStage<? extends T> other, @NonNull Consumer<? super T> action) {
		return applyToEither(other, (t) -> {
			action.accept(t);
			return null;
		});
	}

	@Override
	public @NonNull ContextualFuture<Void> acceptEitherAsync(@NonNull CompletionStage<? extends T> other, @NonNull Consumer<? super T> action) {
		return acceptEitherAsync(other, action, defaultExecutor());
	}

	@Override
	public @NonNull ContextualFuture<Void> acceptEitherAsync(@NonNull CompletionStage<? extends T> other,
	                                                         @NonNull Consumer<? super T> action,
	                                                         @NonNull Executor executor) {
		return applyToEitherAsync(other, (t) -> {
			action.accept(t);
			return null;
		}, executor);
	}

	@Override
	public @NonNull ContextualFuture<Void> runAfterEither(@NonNull CompletionStage<?> other, @NonNull Runnable action) {
		Future<?> otherFuture = toVertxFuture(other);
		return mapStage(eitherSettled(future, otherFuture), null, ignored -> {
			action.run();
			return null;
		});
	}

	@Override
	public @NonNull ContextualFuture<Void> runAfterEitherAsync(@NonNull CompletionStage<?> other, @NonNull Runnable action) {
		return runAfterEitherAsync(other, action, defaultExecutor());
	}

	@Override
	public @NonNull ContextualFuture<Void> runAfterEitherAsync(@NonNull CompletionStage<?> other, @NonNull Runnable action,
	                                                           @NonNull Executor executor) {
		Future<?> otherFuture = toVertxFuture(other);
		return mapStage(eitherSettled(future, otherFuture), Objects.requireNonNull(executor), ignored -> {
			action.run();
			return null;
		});
	}

	@Override
	public <U> @NonNull ContextualFuture<U> thenCompose(@NonNull Function<? super T, ? extends CompletionStage<U>> fn) {
		return composeStage(future, null, value -> toVertxFuture(fn.apply(value)));
	}

	@Override
	public <U> @NonNull ContextualFuture<U> thenComposeAsync(@NonNull Function<? super T, ? extends CompletionStage<U>> fn) {
		return thenComposeAsync(fn, defaultExecutor());
	}

	@Override
	public <U> @NonNull ContextualFuture<U> thenComposeAsync(@NonNull Function<? super T, ? extends CompletionStage<U>> fn,
	                                                         @NonNull Executor executor) {
		return composeStage(future, Objects.requireNonNull(executor), value -> toVertxFuture(fn.apply(value)));
	}

	@Override
	public <U> @NonNull ContextualFuture<U> handle(@NonNull BiFunction<? super T, Throwable, ? extends U> fn) {
		return handleStage(future, null, ar -> Future.succeededFuture(fn.apply(ar.result(), ar.cause())));
	}

	@Override
	public <U> @NonNull ContextualFuture<U> handleAsync(@NonNull BiFunction<? super T, Throwable, ? extends U> fn) {
		return handleAsync(fn, defaultExecutor());
	}

	@Override
	public <U> @NonNull ContextualFuture<U> handleAsync(@NonNull BiFunction<? super T, Throwable, ? extends U> fn,
	                                                    @NonNull Executor executor) {
		return handleStage(future, Objects.requireNonNull(executor),
				ar -> Future.succeededFuture(fn.apply(ar.result(), ar.cause())));
	}

	@Override
	public @NonNull ContextualFuture<T> whenComplete(@NonNull BiConsumer<? super T, ? super Throwable> action) {
		return whenCompleteStage(action, null);
	}

	@Override
	public @NonNull ContextualFuture<T> whenCompleteAsync(@NonNull BiConsumer<? super T, ? super Throwable> action) {
		return whenCompleteAsync(action, defaultExecutor());
	}

	@Override
	public @NonNull ContextualFuture<T> whenCompleteAsync(@NonNull BiConsumer<? super T, ? super Throwable> action,
	                                                      @NonNull Executor executor) {
		return whenCompleteStage(action, Objects.requireNonNull(executor));
	}

	private ContextualFuture<T> whenCompleteStage(BiConsumer<? super T, ? super Throwable> action,
	                                               @Nullable Executor executor) {
		return handleStage(future, executor, ar -> {
			try {
				action.accept(ar.result(), ar.cause());
			} catch (Throwable cause) {
				// The source failure takes precedence over a failure in the completion action.
				return Future.failedFuture(ar.failed() ? ar.cause() : cause);
			}
			return ar.succeeded() ? Future.succeededFuture(ar.result()) : Future.failedFuture(ar.cause());
		});
	}

	@Override
	public @NonNull ContextualFuture<T> exceptionally(@NonNull Function<Throwable, ? extends T> fn) {
		return recoverStage(future, null, cause -> Future.succeededFuture(fn.apply(cause)));
	}

	@Override
	public @NonNull ContextualFuture<T> exceptionallyAsync(@NonNull Function<Throwable, ? extends T> fn) {
		return exceptionallyAsync(fn, defaultExecutor());
	}

	@Override
	public @NonNull ContextualFuture<T> exceptionallyAsync(@NonNull Function<Throwable, ? extends T> fn, @NonNull Executor executor) {
		return recoverStage(future, Objects.requireNonNull(executor), cause -> Future.succeededFuture(fn.apply(cause)));
	}

	@Override
	public @NonNull ContextualFuture<T> exceptionallyCompose(@NonNull Function<Throwable, ? extends CompletionStage<T>> fn) {
		return recoverStage(future, null, cause -> toVertxFuture(fn.apply(cause)));
	}

	@Override
	public @NonNull ContextualFuture<T> exceptionallyComposeAsync(@NonNull Function<Throwable, ? extends CompletionStage<T>> fn) {
		return exceptionallyComposeAsync(fn, defaultExecutor());
	}

	@Override
	public @NonNull ContextualFuture<T> exceptionallyComposeAsync(@NonNull Function<Throwable, ? extends CompletionStage<T>> fn,
	                                                              @NonNull Executor executor) {
		return recoverStage(future, Objects.requireNonNull(executor), cause -> toVertxFuture(fn.apply(cause)));
	}

	@Override
	public <U> @NonNull ContextualFuture<U> newIncompleteFuture() {
		return new ContextualFuture<>(promiseOn(sourceContext(future)));
	}

	@Override
	public @NonNull CompletableFuture<T> toCompletableFuture() {
		return this;
	}

	/**
	 * Converts this wrapper back into the underlying Vert.x Future.
	 *
	 * @return the underlying Vert.x Future.
	 */
	public @NonNull Future<T> toVertxFuture() {
		return future;
	}

	/**
	 * Cancels this future, if it is not complete yet: it completes exceptionally with a
	 * {@link CancellationException}. As for a CompletableFuture, the operation that would have completed it
	 * is not interrupted; its result, when it comes, is ignored.
	 *
	 * @param mayInterruptIfRunning ignored, as for a CompletableFuture
	 * @return {@code true} if this future is now cancelled
	 */
	@Override
	public boolean cancel(boolean mayInterruptIfRunning) {
		return completeExceptionally(new CancellationException()) || isCancelled();
	}

	@Override
	public boolean isCancelled() {
		return future.cause() instanceof CancellationException;
	}

	@Override
	public boolean isDone() {
		return future.isComplete();
	}

	@Override
	public boolean isCompletedExceptionally() {
		return future.failed();
	}

	/**
	 * Blocks and waits for the result of this future.
	 * <p><strong>Warning:</strong> This method must not be called from a Vert.x event loop
	 * or worker thread, as it will block the reactive runtime.
	 *
	 * @return the result of the future or {@code null}
	 * @throws IllegalStateException if called on a Vert.x thread
	 * @throws ExecutionException    if the future completed exceptionally
	 * @throws InterruptedException  if the thread was interrupted
	 */
	@Override
	public T get() throws InterruptedException, ExecutionException {
		CountDownLatch latch = pendingCompletion();
		if (latch != null)
			latch.await();

		return resultOrThrow();
	}

	private @Nullable CountDownLatch pendingCompletion() {
		Future<T> current = future;
		if (current.isComplete())
			return null;
		if (Context.isOnVertxThread() || Context.isOnEventLoopThread())
			throw new IllegalStateException("Cannot be called on a vertx thread or event loop thread");

		CountDownLatch latch = new CountDownLatch(1);
		current.onComplete(ar -> latch.countDown());
		return latch;
	}

	/**
	 * Returns the result of the now-complete future, or throws its failure wrapped in an
	 * {@link ExecutionException}. A complete Vert.x future is always either succeeded or failed.
	 */
	private T resultOrThrow() throws ExecutionException {
		Future<T> f = future;
		if (f.succeeded())
			return f.result();
		Throwable cause = f.cause();
		if (cause instanceof CancellationException cancelled)
			throw cancelled;
		if (cause instanceof CompletionException wrapped && wrapped.getCause() != null)
			cause = wrapped.getCause();
		throw new ExecutionException(cause);
	}

	/**
	 * Blocks and waits for the result of this future.
	 * <p><strong>Warning:</strong> This method must not be called from a Vert.x event loop
	 * or worker thread, as it will block the reactive runtime.
	 *
	 * @param timeout the maximum time to wait
	 * @param unit    the time unit of the timeout argument
	 * @return the result of the future
	 * @throws TimeoutException if the specified waiting time elapses before completion
	 * @throws IllegalStateException if called on a Vert.x thread
	 * @throws ExecutionException    if the future completed exceptionally
	 * @throws InterruptedException  if the thread was interrupted
	 */
	@Override
	public T get(long timeout, @NonNull TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
		CountDownLatch latch = pendingCompletion();
		if (latch != null && !latch.await(timeout, unit))
			throw new TimeoutException();

		return resultOrThrow();
	}

	@Override
	public T join() {
		try {
			CountDownLatch latch = pendingCompletion();
			if (latch != null)
				latch.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new CompletionException(e);
		}
		return getNow(null);
	}

	@Override
	public T getNow(T valueIfAbsent) {
		Future<T> f = future;
		if (!f.isComplete())
			return valueIfAbsent;
		if (f.succeeded())
			return f.result();

		Throwable cause = f.cause();
		if (cause instanceof CancellationException cancelled)
			throw cancelled;
		throw cause instanceof CompletionException ce ? ce : new CompletionException(cause);
	}

	// Vert.x PromiseImpl.future() returns the promise itself. A settled future may instead
	// be an immutable success or failure and must reject further completion attempts.
	@SuppressWarnings("unchecked")
	@Override
	public boolean complete(T value) {
		return future instanceof Promise<?> promise && ((Promise<T>) promise).tryComplete(value);
	}

	@Override
	public @NonNull ContextualFuture<T> completeAsync(@NonNull Supplier<? extends T> supplier, @NonNull Executor executor) {
		Objects.requireNonNull(supplier);
		Objects.requireNonNull(executor);
		executor.execute(() -> {
			if (isDone())
				return;
			try {
				complete(supplier.get());
			} catch (Throwable cause) {
				completeExceptionally(dependentFailure(cause));
			}
		});
		return this;
	}

	@Override
	public @NonNull ContextualFuture<T> completeAsync(@NonNull Supplier<? extends T> supplier) {
		return completeAsync(supplier, defaultExecutor());
	}

	@Override
	public boolean completeExceptionally(Throwable ex) {
		Objects.requireNonNull(ex);
		return future instanceof Promise<?> promise && promise.tryFail(ex);
	}

	/**
	 * Completes this future with a {@link TimeoutException} if it is not complete within the given time,
	 * and returns it, as CompletableFuture does. The operation behind it is not stopped.
	 */
	@Override
	public @NonNull ContextualFuture<T> orTimeout(long timeout, @NonNull TimeUnit unit) {
		Objects.requireNonNull(unit);
		return completeAfter(timeout, unit, () -> completeExceptionally(new TimeoutException()));
	}

	/**
	 * Completes this future with the given value if it is not complete within the given time, and returns
	 * it, as CompletableFuture does. The operation behind it is not stopped.
	 */
	@Override
	public @NonNull ContextualFuture<T> completeOnTimeout(T value, long timeout, @NonNull TimeUnit unit) {
		Objects.requireNonNull(unit);
		return completeAfter(timeout, unit, () -> complete(value));
	}

	// Runs the completion after the delay unless this future completes first, in which case the timer is
	// dropped at once rather than kept until it would have fired.
	private ContextualFuture<T> completeAfter(long timeout, TimeUnit unit, Runnable completion) {
		Future<T> source = future;
		if (source.isComplete())
			return this;

		ContextInternal context = (ContextInternal) sourceContext(source);
		if (context != null) {
			if (timeout <= 0) {
				context.runOnContext(v -> completion.run());
			} else {
				Timer timer = context.timer(timeout, unit);
				timer.onSuccess(v -> completion.run());
				source.onComplete(ar -> timer.cancel());
			}
		} else {
			CompletableFuture<Void> timer = new CompletableFuture<Void>().orTimeout(timeout, unit);
			timer.exceptionallyAsync(err -> {
				completion.run();
				return null;
			}, defaultExecutor());
			source.onComplete(ar -> timer.complete(null));
		}
		return this;
	}

	// Existing stages and blocking waiters hold the old promise. Wake them even if the producer
	// never finishes. New stages see the forced result on the same context.
	@SuppressWarnings("unchecked")
	private void obtrude(T value, @Nullable Throwable cause) {
		Future<T> previous;
		synchronized (this) {
			previous = future;
			future = completedOn(contextOf(previous), value, cause);
			if (cause == null)
				super.obtrudeValue(value);
			else
				super.obtrudeException(cause);
		}
		if (previous instanceof Promise<?> promise && !previous.isComplete())
			settle((Promise<T>) promise, value, cause);
	}

	/**
	 * Forcibly sets the result of this future, whether or not it is already complete, as CompletableFuture
	 * does. Meant for error recovery; stages that already ran are not run again.
	 */
	@Override
	public void obtrudeValue(T value) {
		obtrude(value, null);
	}

	/**
	 * Forcibly makes this future fail, whether or not it is already complete, as CompletableFuture does.
	 * Meant for error recovery; stages that already ran are not run again.
	 */
	@Override
	public void obtrudeException(Throwable ex) {
		Objects.requireNonNull(ex);
		obtrude(null, ex);
	}

	@Override
	public @NonNull ContextualFuture<T> copy() {
		return new ContextualFuture<>(this);
	}

	@Override
	public @NonNull CompletionStage<T> minimalCompletionStage() {
		return new MinimalStage<>(this);
	}

	/**
	 * A reduced view of ContextualFuture that exposes only {@link CompletionStage} operations,
	 * disabling mutation methods such as {@code complete()}, {@code cancel()}, etc.
	 * <p>
	 * This is used by {@link #minimalCompletionStage()} to comply with the
	 * {@link CompletableFuture#minimalCompletionStage()} contract.
	 */
	static final class MinimalStage<T> extends ContextualFuture<T> {
		MinimalStage(@NonNull ContextualFuture<T> parent) {
			super(parent);
		}

		@Override
		public T get() {
			throw new UnsupportedOperationException();
		}

		@Override
		public T get(long timeout, @NonNull TimeUnit unit) {
			throw new UnsupportedOperationException();
		}

		@Override
		public T getNow(T valueIfAbsent) {
			throw new UnsupportedOperationException();
		}

		@Override
		public T join() {
			throw new UnsupportedOperationException();
		}

		@Override
		public boolean complete(T value) {
			throw new UnsupportedOperationException();
		}

		@Override
		public boolean completeExceptionally(Throwable ex) {
			throw new UnsupportedOperationException();
		}

		@Override
		public boolean cancel(boolean mayInterruptIfRunning) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void obtrudeValue(T value) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void obtrudeException(Throwable ex) {
			throw new UnsupportedOperationException();
		}

		@Override
		public boolean isDone() {
			throw new UnsupportedOperationException();
		}

		@Override
		public boolean isCancelled() {
			throw new UnsupportedOperationException();
		}

		@Override
		public boolean isCompletedExceptionally() {
			throw new UnsupportedOperationException();
		}

		@Override
		public int getNumberOfDependents() {
			throw new UnsupportedOperationException();
		}

		@Override
		public @NonNull MinimalStage<T> completeAsync(@NonNull Supplier<? extends T> supplier, @NonNull Executor executor) {
			throw new UnsupportedOperationException();
		}

		@Override
		public @NonNull MinimalStage<T> completeAsync(@NonNull Supplier<? extends T> supplier) {
			throw new UnsupportedOperationException();
		}

		@Override
		public @NonNull MinimalStage<T> orTimeout(long timeout, @NonNull TimeUnit unit) {
			throw new UnsupportedOperationException();
		}

		@Override
		public @NonNull MinimalStage<T> completeOnTimeout(@NonNull T value, long timeout, @NonNull TimeUnit unit) {
			throw new UnsupportedOperationException();
		}

		@Override
		public @NonNull CompletableFuture<T> toCompletableFuture() {
			return copy();
		}
	}
}
