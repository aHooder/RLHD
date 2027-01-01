package rs117.hd.api;

import com.google.common.collect.HashMultimap;
import com.google.common.collect.SetMultimap;
import java.awt.Color;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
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

/**
 * Transport over RuneLite's EventBus. Namespace is always "117hd:v1"; names are fixed, e.g. "command:ping",
 * "result:ping", "subscribe:startup" or "error:protocol". The envelope has these fields:
 * - sender: nonempty plugin ID, other than "*"; IDs are routing labels, not authenticated identities.
 * - target: plugin ID or "*" for broadcast; omitted means 117 HD.
 * - id: optional nonempty String, Integer or Long, echoed in replies. Required for asynchronous commands.
 * - data: optional {@code Map<String, Object>} containing the operation's arguments or result.
 * - retain/release: optional paired Runnables for async input borrowing, described below.
 * Errors, including broadcast-command errors, are returned to the sender. Their data contains "request" (the
 * original message name) and "message" (printable explanation); the error name identifies the error category.
 * Results and errors never elicit errors. Unknown envelope/result fields must be ignored for forward compatibility.
 * <pre>{@code
 * eventBus.post(new PluginMessage("117hd:v1", "command:ping", Map.of("sender", "my-plugin", "id", 1L)));
 * // Response: namespace "117hd:v1", name "result:ping", envelope
 * // {sender: "117hd", target: "my-plugin", id: 1L, data: {}}
 * }</pre>
 * <p>
 * Envelopes and payloads are borrowed until the receiving callback returns. Do not mutate them or retain them:
 * copy what you need before returning. HD pools outgoing envelopes per thread and nesting depth, exposing them
 * through read-only maps. For asynchronous execution HD copies the argument map, not its referenced objects;
 * commands must specify ownership of mutable values such as arrays and models separately. Async mutable inputs may
 * supply retain/release Runnables in the envelope: retain runs synchronously before scheduling, and release runs
 * exactly once after the last access, including reply dispatch, failure, and completion after shutdown. Retain must
 * either succeed or throw without acquiring ownership. Release must be thread-safe and may run on any completing
 * thread, including the posting thread. Both callbacks must be nonblocking. No callback runs under an API lock.
 * Async result envelopes provide a retain Supplier<Runnable>. Call get() during delivery to retain the result;
 * keep and invoke the returned idempotent Runnable when finished. Otherwise results are released automatically
 * after post returns, or without delivery if stale. Input leases also stay alive while an echoed result is retained.
 * Never retain the pooled envelope itself. Retention callbacks must not be called after delivery without an
 * existing lease. Scene invalidation can invalidate contents logically, but cannot safely recycle borrowed memory.
 * The caller keeps its own reference until post returns. Each receiving peer acquires its own reference, so this
 * also works for broadcasts and when HD is stopped (no acquisition). The owner can recycle data at reference count
 * zero; it must not mutate data while any borrower holds a reference. Async calls without callbacks require
 * immutable or independently owned values. A timeout/shutdown alone does not release a running reader's lease.
 * Async admission is bounded globally and per sender, including retained results and previous sessions. On
 * saturation, error:busy is returned before inputs are retained. Discovery reports the limits. These bound counts,
 * not bytes: commands returning large data must also bound their individual allocation sizes.
 * Future async implementations must complete their future only after workers stop accessing inputs: cancelling a
 * CompletableFuture alone does not stop its worker. Long-lived scene/frame resources need a separate contract.
 * <p>
 * Synchronous commands run on the posting thread and finish before post returns. Asynchronous commands report
 * completion on the completing thread. A command requiring the client thread should reject other callers or be
 * explicitly asynchronous; implicitly blocking a worker on the client thread can deadlock rendering. Document and
 * assert thread requirements on receipt using Command.requiresClientThread. Completion means the command has applied its documented
 * effect, not necessarily that a frame displaying it has rendered. Async commands always return a terminal result
 * or error while their session remains active, even if their result has no fields.
 * Nested calls are allowed. Do not post or wait for callbacks while holding a lock another caller may need.
 * Concurrent posting threads have no global delivery order; callbacks must not wait for a later client frame.
 * Request IDs should be unique across restarts while old replies can still arrive. Clear pending requests on
 * shutdown and ignore unmatched replies. IDs correlate requests; they do not deduplicate repeated commands.
 * Broadcast requests can produce multiple replies, one per recipient. HD suppresses asynchronous replies from an
 * earlier HD session. Shutdown stops admission immediately, then clears state and emits shutdown after admitted
 * calls return. Restart waits for that drain without blocking a calling thread. Already admitted callbacks may
 * finish before the shutdown event. Async workers must only compute results using owned/borrowed inputs, not mutate
 * live API/renderer state; applying a result must happen inside the session admission in its completion handler. Requests posted after restart belong to the new session, even if prepared
 * earlier: callers must discard queued requests on shutdown when that would be inappropriate.
 * <p>
 * Startup and shutdown events are broadcast unconditionally. Other sendEvent calls broadcast once if anyone is
 * subscribed. Subscriptions indicate demand, not exclusive delivery: recipients must filter broadcast events.
 * Subscribe/unsubscribe are idempotent. Subscriptions and resource handles are session-scoped: resubscribe and
 * recreate resources after startup.
 * Internal HdEvent payloads follow the same borrowed lifetime as PluginMessage payloads.
 * <p>
 * Commands:
 * - ping: no parameters. Synchronous, answered with an empty result. Lets a plugin check that 117 HD is running with
 *   this version of the API.
 * - pingAsync: echoes the data map from RuneLite's executor, exercising async completion and input borrowing.
 * - capabilities: no parameters. Synchronous, returns supported command names with async/result/clientThread flags and event names.
 * - setObjectId: "models" is a {@link Model}[], "objectId" the object ID whose model override they should be drawn
 *   with, or -1 to clear the sender's own assignments. The optional "uvModel" is the same model at rest, with the
 *   same vertices and faces, to generate UVs from. Client thread only, synchronous, no result. See {@link PluginModelRegistry}.
 * - setUnlit: "models" is a {@link Model}[], "unlit" a {@link Boolean}: true to draw them in exactly their own colors,
 *   without lighting or shadows, or false to clear the sender's own assignments. Replaces any object ID assigned to
 *   them, and the other way around. Client thread only, synchronous, no result. See {@link PluginModelRegistry}.
 * - setFog: "depth" is a {@link Number}, the fog depth to raise the area's own to, in the same units as 117 HD's
 *   environments, or -1 to clear the sender's fog. The optional "color" is a {@link Color} to tint the fog with, and
 *   the optional "groundFog" a {@link Number} from 0 to 1, the ground fog opacity to raise the area's own to. Only
 *   applies in the Dynamic fog depth mode, and fades in and out like a change of area: over the optional "fade", a
 *   {@link Number} of seconds from 0 to 60 to fade evenly over, or else the usual length. When several plugins set
 *   fog, the deepest wins. Synchronous, no result. See {@link PluginAtmosphereRegistry}.
 * - setLight: the optional "directional" and "ambient" are {@link Number}s from 0 to 1 which dim the sun and moon's
 *   light and the ambient light, 1 (the default) leaving it unchanged; both at 1 clears the sender's dimming. Applies
 *   with or without the day-night cycle, after night adaptation, and fades like setFog, over the optional "fade".
 *   When several plugins dim the light, the darkest wins. Synchronous, no result.

 */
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

	@RequiredArgsConstructor
	public enum Command {
		ping(false, true, false),
		pingAsync(true, true, false),
		capabilities(false, true, false),
		setObjectId(false, false, true),
		setUnlit(false, false, true),
		setFog(false, false, false),
		setLight(false, false, false),
		;

		final String requestName = "command:" + name();
		final String resultName = "result:" + name();

		public final boolean isAsync;
		public final boolean expectsResult;
		// Applies to synchronous receipt only; async implementations own their scheduling.
		public final boolean requiresClientThread;
	}

	public enum Error {
		protocol,
		exception,
		busy,
		;

		final String messageName = "error:" + name();
	}

	/**
	 * Posted on the {@link EventBus} whenever an event's subscribers change, so that whatever produces a heavy event
	 * only does the work while someone is listening. Delivered in mutation order by the current notification
	 * drainer, outside the subscription lock. Nested/concurrent changes are delivered after the current notification.
	 */
	@RequiredArgsConstructor
	public static final class HdSubscriptionChanged {
		public final Event event;
		// A copy of the event's subscriber IDs after the change
		public final Set<String> subscribers;
	}

	/**
	 * Posted on the {@link EventBus} when another plugin sends 117 HD an event, on the sender's thread.
	 */
	@RequiredArgsConstructor
	public static final class HdEvent {
		public final String senderId;
		public final Event event;
		public final Map<String, Object> data;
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

	private final SetMultimap<Event, String> subscribers = HashMultimap.create();
	private final ArrayDeque<HdSubscriptionChanged> subscriptionChanges = new ArrayDeque<>();
	private boolean notifyingSubscriptions;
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
				"result", command.expectsResult || command.isAsync,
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

	/** Internal result ownership; only JDK Supplier/Runnable interfaces cross the plugin boundary. */
	@RequiredArgsConstructor
	static final class AsyncResult {
		final Map<String, Object> data;
		@Nullable
		final Runnable cleanup;
	}

	private static final class ResultLease implements Supplier<Runnable> {
		private final AtomicInteger references = new AtomicInteger(1);
		private Runnable cleanup;

		ResultLease(Runnable cleanup) {
			this.cleanup = cleanup;
		}

		@Override
		public Runnable get() {
			int count;
			do {
				count = references.get();
				if (count == 0)
					throw new IllegalStateException("Result has already been released");
			} while (!references.compareAndSet(count, count + 1));
			AtomicBoolean released = new AtomicBoolean();
			return () -> {
				if (released.compareAndSet(false, true))
					release();
			};
		}

		void release() {
			if (references.decrementAndGet() == 0) {
				Runnable action = cleanup;
				cleanup = null; // A retained release callback must not retain the result after releasing it.
				action.run();
			}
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
		synchronized (subscribers) {
			subscribers.clear();
			subscriptionChanges.clear();
		}
		pluginModels.clear();
		pluginAtmosphere.clear();
	}

	public boolean hasSubscriberFor(Event event) {
		synchronized (subscribers) {
			return subscribers.containsKey(event);
		}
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
				eventBus.post(new HdEvent(sender, (Event) request.operation, data));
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
		synchronized (subscribers) {
			boolean changed = subscribe ? subscribers.put(event, sender) : subscribers.remove(event, sender);
			if (!changed)
				return;
			subscriptionChanges.addLast(new HdSubscriptionChanged(event, Set.copyOf(subscribers.get(event))));
			if (notifyingSubscriptions)
				return;
			notifyingSubscriptions = true;
		}
		try {
			while (true) {
				HdSubscriptionChanged change;
				synchronized (subscribers) {
					change = subscriptionChanges.pollFirst();
					if (change == null) {
						notifyingSubscriptions = false;
						return;
					}
				}
				eventBus.post(change);
			}
		} catch (Throwable ex) {
			synchronized (subscribers) {
				notifyingSubscriptions = false;
			}
			throw ex;
		}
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
							lease.release();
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
		} else if (command.expectsResult || isAsync(command)) {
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
		@Nullable Supplier<Runnable> retain) {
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
