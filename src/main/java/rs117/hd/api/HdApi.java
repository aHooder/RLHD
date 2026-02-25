package rs117.hd.api;

import com.google.common.collect.HashMultimap;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.PluginMessage;

@Slf4j
@Singleton
public final class HdApi {
	/**
	 * The API is built on top of sending `PluginMessage`s over the `EventBus`, with the following format:
	 * - namespace: "117hd:v1.0:<sender-id>[:target-id|*]"
	 * - message: "<type>:<name>[:message-id]"
	 * - data?: key-value map of parameters or metadata
	 * If target-id is omitted, the target is assumed to be 117 HD.
	 * If message-id is omitted, and the message is a command that has a return value, an error will be posted.
	 * Because the `EventBus` swallows exceptions, errors are also sent as messages.
	 */

	private static final String NAMESPACE = "117hd:v1.0";
	private static final String PEER = "117hd";

	private static final String SEND = NAMESPACE + ":" + PEER;
	private static final String BROADCAST = SEND + ":*";

	/**
	 * Stringify all arguments and join them using ':' as separator, without escape handling.
	 */
//	private static String j(Object... s) {
//		if (s.length == 0)
//			return "";
//		var sb = new StringBuilder(String.valueOf(s[0]));
//		int end = s.length - 1;
//		if (end > 0 && (s[end] == null || String.valueOf(s[end]).isEmpty()))
//			--end;
//		for (int i = 1; i <= end; ++i)
//			sb.append(':').append(s[i]);
//		return sb.toString();
//	}

	public enum Type {
		subscribe,
		unsubscribe,
		event,
		command,
		result,
		error,
	}

	public enum Event {
		startup,
		shutdown,
	}

	@RequiredArgsConstructor
	public enum Command {
		ping,
		;

		public final boolean isAsync;
		public final boolean expectsResult;

		Command() {
			this(false, false);
		}
	}

	public enum Result {
		success,
	}

	public enum Error {
		protocol,
		exception,
	}

	@RequiredArgsConstructor
	public static final class HdSubscriptionChanged {
		public final Event event;
		public final Set<String> subscribers;
	}

	@RequiredArgsConstructor
	public static final class HdEvent {
		public final Event event;
		public final Map<String, Object> data;
	}

	@RequiredArgsConstructor
	public static final class HdCommand {
		final String senderId;
		final String messageId;
		public final Command command;
		public final Map<String, Object> data;
	}

	@RequiredArgsConstructor
	public static final class HdResult {
		final String senderId;
		final String messageId;
		public final Command command;
		public final Map<String, Object> data;
	}

	@Inject
	private EventBus eventBus;

	private final HashMultimap<Event, String> subscribers = HashMultimap.create();
	private final ThreadLocal<ArrayDeque<HdResult>> resultStacks = ThreadLocal.withInitial(ArrayDeque::new);

	public boolean hasSubscriberFor(Event event) {
		return subscribers.containsKey(event);
	}

	public void initialize() {
		eventBus.register(this);
		broadcast(Event.startup);
	}

	public void destroy() {
		broadcast(Event.shutdown);
		eventBus.unregister(this);
		subscribers.clear();
	}

	public void broadcast(Type type, String name, @Nullable Map<String, Object> data) {
		eventBus.post(new PluginMessage(BROADCAST, j(type, name), data == null ? Map.of() : data));
	}

	public void broadcast(Event event) {
		broadcast(Type.event, event.name());
	}

	public void broadcast(Type type, String name) {
		broadcast(type, name, null);
	}

	public void send(String targetId, Event event) {
		send(targetId, Type.event, event.name());
	}

	public void send(String targetId, Type type, String name) {
		send(targetId, type, name, null);
	}

	public void send(String targetId, Type type, String name, @Nullable Map<String, Object> data) {
		eventBus.post(new PluginMessage(j(SEND, targetId), j(type, name), data == null ? Map.of() : data));
	}

	public void broadcast(Error error, String message) {
		broadcast(error, message, null);
	}

	public void broadcast(Error error, String message, @Nullable String messageId) {
		String name = error.toString();
		if (messageId != null)
			name += ":" + messageId;
		broadcast(Type.error, name, Map.of("message", message));
	}

	public void send(String targetId, Error error, String message) {
		send(targetId, error, message, null);
	}

	public void send(String targetId, Error error, String message, @Nullable String messageId) {
		String name = error.toString();
		if (messageId != null)
			name += ":" + messageId;
		broadcast(Type.error, name, Map.of("message", message));
	}

	@Subscribe
	public void onPluginMessage(PluginMessage message) {
		if (!message.getNamespace().startsWith(NAMESPACE))
			return;

		String[] parts = message.getNamespace().split(":", 4);
		String senderId;
		if (parts.length < 2 || (senderId = parts[1]).isEmpty()) {
			broadcast(
				Error.protocol,
				"The namespace field lacks a sender ID. Expected format: \"" + NAMESPACE + ":<sender-id>\"."
			);
			return;
		}

		String targetId = parts.length < 3 ? NAMESPACE : parts[2];
		boolean isBroadcast = false;
		if (!targetId.equals(NAMESPACE) && !(isBroadcast = targetId.equals("*")))
			return; // Not directed at us

		parts = message.getName().split(":", 4);
		String typeString = parts[0];
		if (typeString.isEmpty()) {
			send(senderId, Error.protocol, "The name field lacks a message type. Expected format: \"<type>:<name>\"");
			return;
		}

		String name;
		if (parts.length < 2 || (name = parts[1]).isEmpty()) {
			send(senderId, Error.protocol, "The name field lacks a message name. Expected format: \"<type>:<name>\"");
			return;
		}

		String messageId = parts.length < 3 ? "" : parts[2];

		Type type;
		try {
			type = Type.valueOf(typeString);
		} catch (IllegalArgumentException ex) {
			send(
				senderId,
				Error.protocol,
				String.format("Unknown message type: \"%s\". Known types: %s", typeString, Arrays.toString(Type.values()))
			);
			return;
		}

		switch (type) {
			case event:
			case subscribe:
			case unsubscribe:
				Event event;
				try {
					event = Event.valueOf(name);
				} catch (IllegalArgumentException ex) {
					if (type != Type.event || !isBroadcast)
						send(senderId, Error.exception, String.format("Unknown event: \"%s\"", name));
					return;
				}

				if (type == Type.event) {
					eventBus.post(new HdEvent(event, message.getData()));
				} else {
					boolean changed;
					synchronized (subscribers) {
						if (type == Type.subscribe) {
							changed = subscribers.put(event, senderId);
						} else {
							changed = subscribers.remove(event, senderId);
						}
						if (changed)
							eventBus.post(new HdSubscriptionChanged(event, subscribers.get(event)));
					}
				}
				break;
			case command:
				Command command;
				try {
					command = Command.valueOf(name);
				} catch (IllegalArgumentException ex) {
					if (!isBroadcast)
						send(senderId, Error.protocol, String.format("Unknown command: \"%s\"", name));
					return;
				}

				if (command.expectsResult && command.isAsync && messageId.isEmpty()) {
					send(
						senderId,
						Error.protocol,
						String.format(
							"The name field lacks a message ID, which is required for asynchronous commands that expect a return value. Expected format: \"command:%s:<message-id>\"",
							name
						)
					);
					return;
				}

				var cmd = new HdCommand(senderId, messageId, command, message.getData());
				try {
					eventBus.post(cmd);
					// TODO: this won't work... eventBus swallows errors.
					//  Perhaps wrap our own, or create a new EventBus with a custom exception handler?
				} catch (Throwable ex) {
					send(senderId, Error.exception, )
				}
				break;
			case result:
				// TODO: Implement a thread-local command queue for association of
				send(senderId, Error.exception, String.format("Unexpected result: \"%s\"", name));
				break;
			case error:
				send(senderId, Error.exception, String.format("Unexpected error: \"%s\"", name));
				break;
			default:
				send(senderId, Error.exception, String.format("Message type lacks an implementation: \"%s\"", type));
				break;
		}
	}
}
