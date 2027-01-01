package rs117.hd.api;

import java.awt.Color;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.PluginMessage;
import rs117.hd.model.PluginModelRegistry;
import rs117.hd.scene.PluginAtmosphereRegistry;

/** PluginMessage transport for 117 HD. Protocol, ownership and command contracts are documented in API.md. */
@Slf4j
@Singleton
public class HdApi {
	static final String NAMESPACE = "117hd:v1";
	static final String SELF = "117hd";
	static final String BROADCAST = "*";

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
		;

		final String messageName = "event:" + name();
	}

	public enum Command {
		ping,
		pingAsync(Command.ASYNC),
		capabilities,
		setObjectId(Command.VOID | Command.CLIENT_THREAD),
		setUnlit(Command.VOID | Command.CLIENT_THREAD),
		setFog(Command.VOID),
		setLight(Command.VOID),
		;

		private static final int VOID = 2;
		private static final int ASYNC = 1;
		private static final int CLIENT_THREAD = 4;

		final String requestName = "command:" + name();
		final String resultName = "result:" + name();

		final boolean isAsync;
		final boolean expectsResult;
		final boolean requiresClientThread;

		Command() {
			this(0);
		}

		Command(int flags) {
			isAsync = (flags & ASYNC) != 0;
			// Async commands always acknowledge completion, including void commands.
			expectsResult = isAsync || (flags & VOID) == 0;
			requiresClientThread = (flags & CLIENT_THREAD) != 0;
		}
	}

	public enum Error {
		protocol,
		exception,
		busy,
		;

		final String messageName = "error:" + name();
	}

	/** Synchronous invalidation notice. The shared concurrent set reflects current state, not a snapshot. */
	@RequiredArgsConstructor
	public static final class HdSubscriptionChanged {
		public final Event event;
		// Internal readers must not modify this set. Nested notifications may observe newer state.
		public final Set<String> subscribers;
	}

	@Inject
	private Client client;

	@Inject
	private EventBus eventBus;

	@Inject
	private ScheduledExecutorService executor;

	@Inject
	private PluginModelRegistry pluginModels;

	@Inject
	private PluginAtmosphereRegistry pluginAtmosphere;

	private final Map<Event, HdSubscriptionChanged> subscriptions = new EnumMap<>(Event.class);
	{
		for (Event event : Event.values())
			subscriptions.put(event, new HdSubscriptionChanged(event, ConcurrentHashMap.newKeySet()));
	}

	private static final class Session {
		boolean accepting = true;
		int calls;
	}

	private final Object lifecycle = new Object();
	private volatile Session session;
	private boolean restartRequested;
	// Include retained results and previous sessions: restarting must not bypass these limits.
	private static final int MAX_ASYNC_REQUESTS = 256;
	private static final int MAX_ASYNC_REQUESTS_PER_SENDER = 64;
	private final Map<String, Integer> asyncRequestsBySender = new HashMap<>();
	private int asyncRequests;

	@RequiredArgsConstructor
	private static final class Request {
		final Type type;
		final Enum<?> operation;
	}

	private static final Map<String, Request> REQUESTS = new HashMap<>();
	private static final Map<String, Object> CAPABILITIES;
	static {
		var commands = new HashMap<String, Object>();
		var events = new HashSet<String>();
		for (Command command : Command.values()) {
			REQUESTS.put(command.requestName, new Request(Type.command, command));
			commands.put(command.name(), Map.of(
				"async", command.isAsync,
				"result", command.expectsResult,
				"clientThread", command.requiresClientThread));
		}
		for (Event event : Event.values()) {
			events.add(event.name());
			REQUESTS.put("subscribe:" + event.name(), new Request(Type.subscribe, event));
			REQUESTS.put("unsubscribe:" + event.name(), new Request(Type.unsubscribe, event));
			REQUESTS.put(event.messageName, new Request(Type.event, event));
		}
		CAPABILITIES = Map.of("commands", Map.copyOf(commands), "events", Set.copyOf(events),
			"maxAsyncRequests", MAX_ASYNC_REQUESTS, "maxAsyncRequestsPerSender", MAX_ASYNC_REQUESTS_PER_SENDER);
	}

	/** Internal result ownership; only JDK Function/Runnable interfaces cross the plugin boundary. */
	@RequiredArgsConstructor
	static final class AsyncResult {
		final Map<String, Object> data;
		@Nullable
		final Runnable cleanup;
	}

	private static final class ResultLease implements Function<String, Runnable> {
		private Map<String, Runnable> peers;
		private int references = 1;
		private boolean delivering = true;
		private Runnable cleanup;

		ResultLease(Runnable cleanup) {
			this.cleanup = cleanup;
		}

		@Override
		public synchronized Runnable apply(String peer) {
			if (!delivering)
				throw new IllegalStateException("Retain the result during its delivery");
			if (peer == null || peer.isEmpty() || BROADCAST.equals(peer))
				throw new IllegalArgumentException("Expected a nonempty peer ID other than '*'");
			if (peers == null)
				peers = new HashMap<>();
			return peers.computeIfAbsent(peer, id -> {
				references++;
				AtomicBoolean released = new AtomicBoolean();
				return () -> {
					if (released.compareAndSet(false, true))
						release();
				};
			});
		}

		void finishDelivery() {
			synchronized (this) {
				delivering = false;
				peers = null;
			}
			release();
		}

		private void release() {
			Runnable action;
			synchronized (this) {
				if (--references != 0)
					return;
				action = cleanup;
				cleanup = null;
			}
			action.run();
		}
	}

	private static final class Outbound {
		final Map<String, Object> envelope = new HashMap<>();
		final PluginMessage message;

		Outbound(String name) {
			envelope.put("sender", SELF);
			envelope.put("target", null);
			envelope.put("id", null);
			envelope.put("data", null);
			envelope.put("retain", null);
			message = new PluginMessage(NAMESPACE, name, Collections.unmodifiableMap(envelope));
		}
	}

	// Only fixed outgoing names enter this pool. Nested dispatch borrows another envelope.
	private final ThreadLocal<Map<String, ArrayDeque<Outbound>>> outbound = ThreadLocal.withInitial(HashMap::new);

	public void startUp() {
		Session opened;
		synchronized (lifecycle) {
			if (session != null) {
				if (!session.accepting)
					restartRequested = true;
				return;
			}
			opened = openSession();
		}
		try {
			send(BROADCAST, Event.startup.messageName, null, Map.of());
		} finally {
			leave(opened);
		}
	}

	// Called under lifecycle; registration itself does not invoke subscribers.
	private Session openSession() {
		Session opened = new Session();
		opened.calls = 1; // Include startup notification in the drain.
		session = opened;
		eventBus.register(this);
		return opened;
	}

	/** True once admitted calls and shutdown notification have finished. */
	public boolean isStopped() {
		return session == null;
	}

	public void shutDown() {
		Session closing;
		synchronized (lifecycle) {
			restartRequested = false;
			closing = session;
			if (closing == null || !closing.accepting)
				return;
			closing.accepting = false;
			eventBus.unregister(this);
			if (closing.calls != 0)
				return;
		}
		finishShutdown();
	}

	// Admission is atomic with shutdown, but no API callback runs with lifecycle held.
	private boolean enter(Session expected) {
		synchronized (lifecycle) {
			if (expected == null || session != expected || !expected.accepting)
				return false;
			expected.calls++;
			return true;
		}
	}

	private void leave(Session entered) {
		synchronized (lifecycle) {
			assert entered.calls > 0;
			if (--entered.calls != 0 || entered.accepting)
				return;
		}
		finishShutdown();
	}

	private void finishShutdown() {
		// All admitted calls have returned. Old async completions cannot enter this session again.
		clear();
		Session opened = null;
		try {
			send(BROADCAST, Event.shutdown.messageName, null, Map.of());
		} finally {
			synchronized (lifecycle) {
				session = null;
				if (restartRequested) {
					restartRequested = false;
					opened = openSession();
				}
			}
			if (opened != null) {
				try {
					send(BROADCAST, Event.startup.messageName, null, Map.of());
				} finally {
					leave(opened);
				}
			}
		}
	}

	private void clear() {
		for (Event event : Event.values())
			subscriptions.get(event).subscribers.clear();
		pluginModels.clear();
		pluginAtmosphere.clear();
	}

	public boolean hasSubscriberFor(Event event) {
		return !subscriptions.get(event).subscribers.isEmpty();
	}

	/** Broadcast once if any plugin has expressed interest. */
	public void sendEvent(Event event, Map<String, Object> data) {
		Session current = session;
		if (!enter(current))
			return;
		try {
			if (hasSubscriberFor(event))
				send(BROADCAST, event.messageName, null, data);
		} finally {
			leave(current);
		}
	}

	@Subscribe
	public void onPluginMessage(PluginMessage message) {
		if (!NAMESPACE.equals(message.getNamespace()))
			return;
		Session current = session;
		if (!enter(current))
			return;
		try {
			receive(current, message);
		} finally {
			leave(current);
		}
	}

	private void receive(Session requestSession, PluginMessage message) {
		var envelope = message.getData();
		Object senderValue = envelope.get("sender");
		if (SELF.equals(senderValue))
			return;
		Object target = envelope.get("target");
		if (target != null && !SELF.equals(target) && !BROADCAST.equals(target))
			return;
		// Replies are terminal, including malformed replies, to avoid error-response loops.
		String name = message.getName();
		if (name.startsWith("result:") || name.startsWith("error:"))
			return;
		Object id = envelope.get("id");
		if (!(senderValue instanceof String) || ((String) senderValue).isEmpty() || BROADCAST.equals(senderValue)) {
			fail(BROADCAST, Error.protocol, null, name, "Expected a nonempty sender ID other than '*'");
			return;
		}
		String sender = (String) senderValue;
		if (id != null && !(id instanceof Integer) && !(id instanceof Long) &&
			(!(id instanceof String) || ((String) id).isEmpty())) {
			fail(sender, Error.protocol, null, name, "Expected id to be a nonempty String, Integer or Long");
			return;
		}
		Request request = REQUESTS.get(name);
		if (request == null) {
			fail(sender, Error.protocol, id, name, "Unknown request: " + name);
			return;
		}
		Object payload = envelope.get("data");
		if (payload != null && !(payload instanceof Map)) {
			fail(sender, Error.protocol, id, name, "Expected data to be a Map<String, Object>");
			return;
		}
		@SuppressWarnings("unchecked")
		Map<String, Object> data = payload == null ? Map.of() : (Map<String, Object>) payload;
		switch (request.type) {
			case subscribe:
			case unsubscribe:
				setSubscribed(sender, (Event) request.operation, request.type == Type.subscribe);
				break;
			case event:
				// Interested managers subscribe to the original PluginMessage; do not duplicate dispatch.
				break;
			case command:
				Command command = (Command) request.operation;
				if (!isAsync(command) && command.requiresClientThread && !client.isClientThread()) {
					fail(sender, Error.protocol, id, name, command + " requires the client thread");
					assert false : command + " requires the client thread";
					return;
				}
				if (isAsync(command) && id == null) {
					fail(sender, Error.protocol, null, name, "Asynchronous commands require an id");
					return;
				}
				run(requestSession, sender, command, id, data, envelope);
				break;
			default:
				throw new IllegalStateException("Unexpected request type: " + request.type);
		}
	}

	private void setSubscribed(String sender, Event event, boolean subscribe) {
		HdSubscriptionChanged change = subscriptions.get(event);
		boolean changed = subscribe ? change.subscribers.add(sender) : change.subscribers.remove(sender);
		if (changed)
			eventBus.post(change);
	}

	private void run(Session requestSession, String sender, Command command, @Nullable Object id,
		Map<String, Object> data, Map<String, Object> envelope) {
		Runnable release = null;
		boolean reserved = false;
		try {
			Runnable retain = argument(envelope, "retain", Runnable.class, true);
			Runnable onRelease = argument(envelope, "release", Runnable.class, true);
			if ((retain == null) != (onRelease == null))
				throw new IllegalArgumentException("Supply both retain and release, or neither");
			if (isAsync(command)) {
				if (!reserveAsync(sender)) {
					fail(sender, Error.busy, id, command.requestName, "Too many outstanding async requests or retained results");
					return;
				}
				reserved = true;
				if (retain != null) {
					retain.run();
					release = onRelease;
				}
				// Only the map is copied. A lease protects mutable values until reply dispatch has finished.
				Runnable completionRelease = release;
				executeAsync(sender, command, new HashMap<>(data)).whenComplete((value, ex) -> {
					ResultLease lease = new ResultLease(() -> {
						try {
							if (value != null && value.cleanup != null)
								value.cleanup.run();
						} catch (Exception failure) {
							log.warn("Unable to release API result for {} from {} (id={})", command, sender, id, failure);
						} finally {
							try {
								releaseInputs(sender, command, id, completionRelease);
							} finally {
								finishAsync(sender);
							}
						}
					});
					boolean admitted = enter(requestSession);
					try {
						if (admitted) {
							if (ex == null) {
								send(sender, command.resultName, id, value == null ? Map.of() : value.data, lease);
							} else {
								complete(sender, command, id, null, ex);
							}
						}
					} catch (Exception failure) {
						log.warn("Unable to deliver API completion for {} from {} (id={})", command, sender, id, failure);
					} finally {
						try {
							lease.finishDelivery();
						} finally {
							if (admitted)
								leave(requestSession);
						}
					}
				});
				release = null; // Completion now owns the lease, including when it ran inline.
				reserved = false;
			} else {
				if (retain != null)
					throw new IllegalArgumentException("retain/release are only supported for asynchronous commands");
				Map<String, Object> value = execute(sender, command, data);
				complete(sender, command, id, value, null);
			}
		} catch (Exception ex) {
			complete(sender, command, id, null, ex);
		} finally {
			// Covers executor rejection and any other failure before completion takes ownership.
			try {
				releaseInputs(sender, command, id, release);
			} finally {
				if (reserved)
					finishAsync(sender);
			}
		}
	}

	private boolean reserveAsync(String sender) {
		synchronized (lifecycle) {
			int count = asyncRequestsBySender.getOrDefault(sender, 0);
			if (asyncRequests >= MAX_ASYNC_REQUESTS || count >= MAX_ASYNC_REQUESTS_PER_SENDER)
				return false;
			asyncRequests++;
			asyncRequestsBySender.put(sender, count + 1);
			return true;
		}
	}

	private void finishAsync(String sender) {
		synchronized (lifecycle) {
			int count = asyncRequestsBySender.get(sender);
			if (count == 1) {
				asyncRequestsBySender.remove(sender);
			} else {
				asyncRequestsBySender.put(sender, count - 1);
			}
			asyncRequests--;
		}
	}

	private void releaseInputs(String sender, Command command, Object id, @Nullable Runnable release) {
		if (release == null)
			return;
		try {
			release.run();
		} catch (Exception ex) {
			log.warn("Unable to release API inputs for {} from {} (id={})", command, sender, id, ex);
		}
	}

	private void complete(String sender, Command command, @Nullable Object id, Map<String, Object> value, Throwable ex) {
		if (ex instanceof CompletionException && ex.getCause() != null)
			ex = ex.getCause();
		if (ex instanceof IllegalArgumentException) {
			fail(sender, Error.protocol, id, command.requestName, command + ": " + ex.getMessage());
		} else if (ex != null) {
			log.debug("API command {} from {} failed", command, sender, ex);
			fail(sender, Error.exception, id, command.requestName, command + ": " + ex);
		} else if (command.expectsResult) {
			send(sender, command.resultName, id, value == null ? Map.of() : value);
		}
	}

	CompletableFuture<AsyncResult> executeAsync(String sender, Command command, Map<String, Object> data) {
		if (command == Command.pingAsync)
			return CompletableFuture.supplyAsync(() -> new AsyncResult(data, null), executor);
		throw new UnsupportedOperationException("No asynchronous implementation for " + command);
	}

	/**
	 * Whether the command's result may only be ready after its message's post returns.
	 */
	boolean isAsync(Command command) {
		return command.isAsync;
	}

	/**
	 * Carries out a synchronous command on the posting thread.
	 */
	Map<String, Object> execute(String sender, Command command, Map<String, Object> data) {
		switch (command) {
			case ping:
				break;
			case capabilities:
				return CAPABILITIES;
			case setObjectId:
				pluginModels.setObjectId(
					sender,
					argument(data, "models", Model[].class, false),
					argument(data, "objectId", Integer.class, false),
					argument(data, "uvModel", Model.class, true)
				);
				break;
			case setUnlit:
				pluginModels.setUnlit(
					sender,
					argument(data, "models", Model[].class, false),
					argument(data, "unlit", Boolean.class, false)
				);
				break;
			case setFog: {
				Number groundFog = argument(data, "groundFog", Number.class, true);
				Number fade = argument(data, "fade", Number.class, true);
				pluginAtmosphere.setFog(
					sender,
					argument(data, "depth", Number.class, false).floatValue(),
					argument(data, "color", Color.class, true),
					groundFog == null ? 0 : groundFog.floatValue(),
					fade == null ? -1 : fade.floatValue()
				);
				break;
			}
			case setLight: {
				Number directional = argument(data, "directional", Number.class, true);
				Number ambient = argument(data, "ambient", Number.class, true);
				Number fade = argument(data, "fade", Number.class, true);
				pluginAtmosphere.setLight(
					sender,
					directional == null ? 1 : directional.floatValue(),
					ambient == null ? 1 : ambient.floatValue(),
					fade == null ? -1 : fade.floatValue()
				);
				break;
			}
			default:
				throw new UnsupportedOperationException("No synchronous implementation for " + command);
		}
		return Map.of();
	}

	private static <T> T argument(Map<String, Object> data, String key, Class<T> type, boolean optional) {
		Object value = data.get(key);
		if (value == null && optional)
			return null;
		if (!type.isInstance(value))
			throw new IllegalArgumentException("Expected \"" + key + "\" to be a " + type.getSimpleName());
		return type.cast(value);
	}

	private void fail(String target, Error error, @Nullable Object id, String request, String message) {
		log.debug("API error for {} (request={}, id={}): {}: {}", target, request, id, error, message);
		send(target, error.messageName, id, Map.of("request", request, "message", message));
	}

	private void send(String target, String name, @Nullable Object id, Map<String, Object> data) {
		send(target, name, id, data, null);
	}

	private void send(String target, String name, @Nullable Object id, Map<String, Object> data,
		@Nullable Function<String, Runnable> retain) {
		var pools = outbound.get();
		var pool = pools.get(name);
		if (pool == null) {
			pool = new ArrayDeque<>();
			pools.put(name, pool);
		}
		Outbound message = pool.pollFirst();
		if (message == null)
			message = new Outbound(name);
		message.envelope.put("target", target);
		message.envelope.put("id", id);
		message.envelope.put("data", data);
		message.envelope.put("retain", retain);
		try {
			eventBus.post(message.message);
		} finally {
			// Do not retain another plugin's objects in the thread-local pool.
			message.envelope.put("target", null);
			message.envelope.put("id", null);
			message.envelope.put("data", null);
			message.envelope.put("retain", null);
			if (pool.size() < 4)
				pool.addFirst(message);
		}
	}
}
