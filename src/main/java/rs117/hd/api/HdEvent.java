package rs117.hd.api;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * Enumeration of approved events that can be subscribed to via the 117 HD API.
 */
@AllArgsConstructor
public enum HdEvent {
	MINIMAP;

	@Getter
	private final String eventName;
}
