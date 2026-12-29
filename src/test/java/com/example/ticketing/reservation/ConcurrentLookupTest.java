package com.example.ticketing.reservation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.FutureTask;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class ConcurrentLookupTest {
	private final ConcurrentLookup<Long> lookup = new ConcurrentLookup<>();

	@Test
	@Timeout(10)
	void sharesOnlyOverlappingQueriesForTheSameKey() throws Exception {
		var follower = new FutureTask<>(() -> lookup.get(1L, id -> -1L));
		assertThat(lookup.get(1L, id -> {
			Thread thread = new Thread(follower);
			thread.start();
			while (thread.getState() != Thread.State.WAITING) {
				if (follower.isDone() || Thread.interrupted()) {
					throw new AssertionError("Follower did not wait");
				}
				Thread.yield();
			}
			assertThat(lookup.get(2L, other -> 20L)).isEqualTo(20L);
			return 10L;
		})).isEqualTo(10L);
		assertThat(follower.get()).isEqualTo(10L);
		assertThat(lookup.get(1L, id -> 11L)).isEqualTo(11L);
	}

	@Test
	void failedQueryCanBeRetried() {
		assertThatThrownBy(() -> lookup.get(1L, id -> {
			throw new IllegalStateException();
		})).isInstanceOf(IllegalStateException.class);
		assertThat(lookup.get(1L, id -> 12L)).isEqualTo(12L);
	}
}
