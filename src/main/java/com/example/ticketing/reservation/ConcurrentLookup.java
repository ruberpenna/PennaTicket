package com.example.ticketing.reservation;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** 같은 키에 대해 진행 중인 조회만 공유한다. 완료된 결과는 캐시하지 않는다. */
final class ConcurrentLookup<T> {
	private final ConcurrentHashMap<Long, CompletableFuture<T>> pending = new ConcurrentHashMap<>();

	T get(Long key, Function<Long, T> query) {
		var result = new CompletableFuture<T>();
		var current = pending.putIfAbsent(key, result);
		if (current != null) {
			try {
				return current.join();
			}
			catch (CompletionException e) {
				if (e.getCause() instanceof RuntimeException cause) {
					throw cause;
				}
				throw e;
			}
		}
		try {
			T value = query.apply(key);
			result.complete(value);
			return value;
		}
		catch (RuntimeException | Error failure) {
			result.completeExceptionally(failure);
			throw failure;
		}
		finally {
			pending.remove(key, result);
		}
	}
}
