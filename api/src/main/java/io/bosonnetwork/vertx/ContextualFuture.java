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
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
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
import io.vertx.core.Promise;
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
 * <p>Dependent stages that are not {@code Async} run on the thread that completes the future: for an
 * operation of the Vert.x runtime, typically an event loop. Callers outside Vert.x that do blocking work in
 * them should use the {@code Async} variants with their own executor.
 *
 * <p><strong>Note:</strong> Blocking methods like {@code get()} and {@code join()} must never be called on
 * Vert.x event loop or worker threads, as this will block the reactive runtime.
 *
 * @param <T> the result type
 */

@NullUnmarked
public class ContextualFuture<T> extends CompletableFuture<T> implements java.util.concurrent.Future<T>, CompletionStage<T> {
	// Completes the futures of orTimeout and completeOnTimeout. A single daemon thread that only
	// completes futures; the dependent stages run where the future completes them, as for any completion.
	private static final ScheduledThreadPoolExecutor delayer;
	static {
		delayer = new ScheduledThreadPoolExecutor(1, r -> {
			Thread t = new Thread(r, "ContextualFuture-delayer");
			t.setDaemon(true);
			return t;
		});
		delayer.setRemoveOnCancelPolicy(true);
	}

	/**
	 * The Vert.x Future holding this future's state: a promise this future owns, which the wrapped future
	 * completes - so that the future can also be completed from outside, as a CompletableFuture can. Only
	 * the obtrude methods replace it.
	 */
	volatile @NonNull Future<T> future;

	/**
	 * Wraps an existing Vert.x {@link Future} into a ContextualFuture.
	 * Updates the internal state of this CompletableFuture whenever the Vert.x Future completes.
	 *
	 * @param source the Vert.x Future to wrap
	 */
	protected ContextualFuture(@NonNull Future<T> source) {
		Future<T> own;
		if (source instanceof Promise<?>) {
			// Already a promise: completing it from outside works as it is.
			own = source;
		} else {
			// Anything else is completed by whatever produces it, and by nothing else. Own a promise it
			// completes, so that complete(), cancel() and the timeouts can complete this future first; the
			// source's result then arrives too late and is ignored. The promise is bound to the source's
			// context, as the source is: dependent stages then run on that context, whichever thread
			// completes the future - which is what keeps a call made on a context completing on it.
			Promise<T> promise = promiseOn(source);
			source.onComplete(ar -> settle(promise, ar.result(), ar.cause()));
			own = promise.future();
		}

		this.future = own;
		own.andThen(ar -> {
			// update the internal state of CompletableFuture
			if (ar.succeeded())
				super.complete(ar.result());
			else
				super.completeExceptionally(ar.cause());
		});
	}

	// A promise bound to the context of the given future, if it has one.
	private static <T> Promise<T> promiseOn(Future<?> future) {
		if (future instanceof FutureInternal<?> internal) {
			ContextInternal context = internal.context();
			if (context != null)
				return context.promise();
		}
		return Promise.promise();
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

	private static <U> Future<U> relay(Future<U> source, Promise<U> target) {
		source.onComplete(ar -> settle(target, ar.result(), dependentFailure(ar.cause())));
		return target.future();
	}

	private static <U> ContextualFuture<U> dependent(Future<U> source) {
		return of(relay(source, promiseOn(source)));
	}

	// The returned stage owns the result used to decide whether its action should run.
	private static <U> ContextualFuture<U> dependent(Future<?> source, Function<Future<U>, Future<U>> build) {
		Promise<U> result = promiseOn(source);
		return of(relay(build.apply(result.future()), result));
	}

	private static <U> Future<U> runContinuation(Future<U> result, @Nullable Executor executor,
	                                             Supplier<Future<U>> action) {
		if (result.isComplete())
			return result;
		if (executor == null)
			return action.get();

		Promise<U> running = Promise.promise();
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
		return (Future<U>) Future.fromCompletionStage(stage);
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

		Promise<T> promise = Promise.promise();
		future.whenComplete((value, cause) -> settle(promise, value, cause));
		return of(promise.future());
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
		Context caller = Vertx.currentContext();
		if (caller == null || (future instanceof FutureInternal<?> internal && internal.context() == caller))
			return future;

		// A completed future's result is fixed: hand it over at once rather than through the future's own
		// context. Going through it, a call answered from a cache took two hops whenever the entry was
		// loaded on another context and none otherwise, so calls made in order could finish out of order
		// (a messaging client stored messages that way).
		ContextInternal callerContext = (ContextInternal) caller;
		if (future.isComplete())
			return future.succeeded() ? callerContext.succeededFuture(future.result()) : callerContext.failedFuture(future.cause());

		Promise<T> promise = callerContext.promise();
		future.onComplete(ar -> settle(promise, ar.result(), ar.cause()));
		return promise.future();
	}

	/**
	 * Wraps a Vert.x Future completed on the calling thread's Vert.x context: see {@link #onCaller(Future)}.
	 *
	 * @param future the API's future
	 * @param <T>    the result type
	 * @return a ContextualFuture of the caller's context
	 */
	public static <T> @NonNull ContextualFuture<T> ofCaller(@NonNull Future<T> future) {
		return new ContextualFuture<>(onCaller(future));
	}

	/**
	 * Wraps a Vert.x Promise completed on the calling thread's Vert.x context: see {@link #onCaller(Future)}.
	 *
	 * @param promise the API's promise
	 * @param <T>     the result type
	 * @return a ContextualFuture of the caller's context
	 */
	public static <T> @NonNull ContextualFuture<T> ofCaller(@NonNull Promise<T> promise) {
		return new ContextualFuture<>(onCaller(promise.future()));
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
			return work.get();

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
	 * otherwise on the event loop context Vert.x gives that caller.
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
	 */
	public static <T> @NonNull Future<T> callOnVertxThread(@NonNull Vertx vertx, @NonNull Supplier<Future<T>> work) {
		if (Vertx.currentContext() != null)
			return work.get();

		return callOnContext(vertx.getOrCreateContext(), work);
	}

	/**
	 * Creates a failed ContextualFuture from a Throwable.
	 *
	 * @param cause the cause of the failure
	 * @param <U>   the type of the ContextualFuture Future result
	 * @return a new ContextualFuture with a failure cause
	 */
	public static <U> @NonNull ContextualFuture<U> failedFuture(@NonNull Throwable cause) {
		return new ContextualFuture<>(Future.failedFuture(cause));
	}

	/**
	 * Creates a failed ContextualFuture from an error message.
	 *
	 * @param cause the error message of the failure
	 * @param <U>   the type of the ContextualFuture Future result
	 * @return a new ContextualFuture with a failure cause as a String.
	 */
	public static <U> @NonNull ContextualFuture<U> failedFuture(@NonNull String cause) {
		return new ContextualFuture<>(Future.failedFuture(cause));
	}

	/**
	 * Creates a successfully completed ContextualFuture with a {@code null} result.
	 *
	 * @param <U> the type of the ContextualFuture Future result
	 * @return a new ContextualFuture with a {@code null} result.
	 */
	public static <U> @NonNull ContextualFuture<U> succeededFuture() {
		return new ContextualFuture<>(Future.succeededFuture());
	}

	/**
	 * Creates a successfully completed ContextualFuture with the given result.
	 *
	 * @param result the result of the future
	 * @param <U>    the type of the ContextualFuture Future result
	 * @return a new ContextualFuture with the given result
	 */
	public static <U> @NonNull ContextualFuture<U> succeededFuture(U result) {
		return new ContextualFuture<>(Future.succeededFuture(result));
	}

	/**
	 * Like {@link #either(Future)} but value-agnostic: settles on the first of the two to complete.
	 */
	private static @NonNull Future<Void> eitherSettled(@NonNull Future<?> a, @NonNull Future<?> b) {
		Promise<Void> settled = Promise.promise();
		a.onComplete(ar -> {
			if (ar.succeeded())
				settled.tryComplete();
			else
				settled.tryFail(ar.cause());
		});
		b.onComplete(ar -> {
			if (ar.succeeded())
				settled.tryComplete();
			else
				settled.tryFail(ar.cause());
		});
		return settled.future();
	}

	/**
	 * Returns a new ContextualFuture that is completed when all the given futures complete.
	 *
	 * @param futures the futures to wait for
	 * @return a new ContextualFuture that is completed when all the given futures complete
	 */
	public static @NonNull ContextualFuture<Void> allOf(@NonNull ContextualFuture<?>... futures) {
		List<? extends Future<?>> vfs = Arrays.stream(futures).map(f -> f.future).collect(Collectors.toUnmodifiableList());
		Future<Void> cf = Future.all(vfs).mapEmpty();
		return dependent(cf);
	}

	/**
	 * Returns a new ContextualFuture that is completed when all the given futures complete.
	 *
	 * @param futures the collection of futures to wait for
	 * @return a new ContextualFuture that is completed when all the given futures complete
	 */
	public static @NonNull ContextualFuture<Void> allOf(@NonNull Collection<ContextualFuture<?>> futures) {
		List<? extends Future<?>> vfs = futures.stream().map(f -> f.future).collect(Collectors.toUnmodifiableList());
		Future<Void> cf = Future.all(vfs).mapEmpty();
		return dependent(cf);
	}

	/**
	 * Returns a new ContextualFuture that is completed when any of the given futures succeed.
	 *
	 * @param futures the futures to wait for
	 * @return a new ContextualFuture that is completed when any of the given futures succeed
	 */
	public static @NonNull ContextualFuture<Void> anyOf(@NonNull ContextualFuture<?>... futures) {
		List<? extends Future<?>> vfs = Arrays.stream(futures).map(f -> f.future).collect(Collectors.toUnmodifiableList());
		Future<Void> cf = Future.any(vfs).mapEmpty();
		return dependent(cf);
	}

	/**
	 * Returns a new ContextualFuture that is completed when any of the given futures succeed.
	 *
	 * @param futures the collection of futures to wait for
	 * @return a new ContextualFuture that is completed when any of the given futures succeed
	 */
	public static @NonNull ContextualFuture<Void> anyOf(@NonNull Collection<ContextualFuture<?>> futures) {
		List<? extends Future<?>> vfs = futures.stream().map(f -> f.future).collect(Collectors.toUnmodifiableList());
		Future<Void> cf = Future.any(vfs).mapEmpty();
		return dependent(cf);
	}

	@Override
	public @NonNull Executor defaultExecutor() {
		Context context = Vertx.currentContext();
		if (context != null) {
			return (r) -> context.executeBlocking(() -> {
				r.run();
				return null;
			});
		} else {
			return super.defaultExecutor();
		}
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
		// The behavior of Future.all is similar to CompletableFuture.thenCombine...
		return mapStage(Future.all(source, otherFuture), null, ignored -> fn.apply(source.result(), otherFuture.result()));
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
		return mapStage(Future.all(source, otherFuture), Objects.requireNonNull(executor),
				ignored -> fn.apply(source.result(), otherFuture.result()));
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
		Promise<T> settled = Promise.promise();
		future.onComplete(ar -> {
			if (ar.succeeded())
				settled.tryComplete(ar.result());
			else
				settled.tryFail(ar.cause());
		});
		other.onComplete(ar -> {
			if (ar.succeeded())
				settled.tryComplete(ar.result());
			else
				settled.tryFail(ar.cause());
		});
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
		Promise<U> promise = Promise.promise();
		return of(promise.future());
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
	 * @return the result of the future or {@code null} if the specified waiting time elapses before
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

	@SuppressWarnings("unchecked")
	@Override
	public boolean complete(T value) {
		// The state is always a promise this future owns (see the constructor), unless an obtrude method
		// replaced it with a completed future - which cannot be completed again. This relies on the Vert.x
		// contract that Promise.promise().future() returns the promise itself (true on Vert.x 4.x/5.x).
		Future<T> f = future;
		return f instanceof Promise<?> promise && ((Promise<T>) promise).tryComplete(value);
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
		Future<T> f = future;
		return f instanceof Promise<?> promise && promise.tryFail(ex);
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
		if (!future.isComplete()) {
			ScheduledFuture<?> timer = delayer.schedule(completion, timeout, unit);
			future.onComplete(ar -> timer.cancel(false));
		}
		return this;
	}

	/**
	 * Forcibly sets the result of this future, whether or not it is already complete, as CompletableFuture
	 * does. Meant for error recovery; stages that already ran are not run again.
	 */
	@Override
	public void obtrudeValue(T value) {
		future = Future.succeededFuture(value);
		super.obtrudeValue(value);
	}

	/**
	 * Forcibly makes this future fail, whether or not it is already complete, as CompletableFuture does.
	 * Meant for error recovery; stages that already ran are not run again.
	 */
	@Override
	public void obtrudeException(Throwable ex) {
		Objects.requireNonNull(ex);
		future = Future.failedFuture(ex);
		super.obtrudeException(ex);
	}

	@Override
	public @NonNull ContextualFuture<T> copy() {
		return dependent(future);
	}

	@Override
	public @NonNull CompletionStage<T> minimalCompletionStage() {
		return new MinimalStage<>(future);
	}

	/**
	 * A reduced view of ContextualFuture that exposes only {@link CompletionStage} operations,
	 * disabling mutation methods such as {@code complete()}, {@code cancel()}, etc.
	 * <p>
	 * This is used by {@link #minimalCompletionStage()} to comply with the
	 * {@link CompletableFuture#minimalCompletionStage()} contract.
	 */
	static final class MinimalStage<T> extends ContextualFuture<T> {
		MinimalStage(@NonNull Future<T> future) {
			super(relay(future, promiseOn(future)));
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

		/*/
		@Override
		public void obtrudeValue(T value) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void obtrudeException(Throwable ex) {
			throw new UnsupportedOperationException();
		}
		*/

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
			return dependent(future);
		}
	}
}
