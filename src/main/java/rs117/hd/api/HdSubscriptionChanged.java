package rs117.hd.api;

import java.util.Set;
import lombok.RequiredArgsConstructor;

/**
 * Synchronous invalidation notice. The shared concurrent set reflects current state, not a snapshot.
 */
@RequiredArgsConstructor
public final class HdSubscriptionChanged {
	public final HdApi.Event event;
	// Internal readers must not modify this set. Nested notifications may observe newer state.
	public final Set<String> subscribers;
}
