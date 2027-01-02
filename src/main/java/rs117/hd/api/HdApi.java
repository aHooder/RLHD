package rs117.hd.api;

import java.awt.Color;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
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
import rs117.hd.scene.PluginResourcePackRegistry;

/**
 * PluginMessage transport for 117 HD. Protocol, ownership and command contracts are documented in API.md.
 */
@Slf4j
@Singleton
public class HdApi {
	static final String NAMESPACE = "117hd:v1";
	static final String SELF = "117hd";
	static final String BROADCAST = "*";

	// Include retained results and previous sessions: restarting must not bypass these limits.
	private static final int MAX_ASYNC_REQUESTS = 64;
	private static final int MAX_ASYNC_REQUESTS_PER_SENDER = 16;

	public enum Type {
		subscribe,
		unsubscribe,
		event,
		command,
		result,
		error,
	}

	public enum Event {
		minimap,
		startup,
		shutdown,
		;

		final String messageName = "event:" + name();
	}

	private static final int ASYNC = 1;
	private static final int VOID = 2;
	private static final int CLIENT_THREAD = 4;
	private static final int RETAIN_INPUTS = 8;

	public enum Command {
		ping,
		pingAsync(ASYNC | RETAIN_INPUTS),
		capabilities,
		setObjectId(VOID | CLIENT_THREAD),
		setUnlit(VOID | CLIENT_THREAD),
		setFog(VOID),
		setLight(VOID),
		setResourcePacks(VOID | CLIENT_THREAD),
		;

		final String requestName = "command:" + name();
		final String resultName = "result:" + name();

		final boolean isAsync;
		final boolean expectsResult;
		final boolean requiresClientThread;
		final boolean retainsInputs;

		Command() {
			this(0);
		}

		Command(int flags) {
			isAsync = (flags & ASYNC) != 0;
			// Async commands always acknowledge completion, including void commands.
			expectsResult = isAsync || (flags & VOID) == 0;
			requiresClientThread = (flags & CLIENT_THREAD) != 0;
			retainsInputs = (flags & RETAIN_INPUTS) != 0;
			if (retainsInputs && !isAsync)
				throw new IllegalArgumentException("Retained inputs require async completion for cleanup");
		}
	}

	public enum Error {
		protocol,
		exception,
		busy,
		;

		final String messageName = "error:" + name();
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

	@Inject
	private PluginResourcePackRegistry resourcePacks;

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
			commands.put(
				command.name(),
				Map.of(
					"async", command.isAsync,
					"result", command.expectsResult,
					"clientThread", command.requiresClientThread,
					"retainsInputs", command.retainsInputs
				)
			);
		}
		for (Event event : Event.values()) {
			events.add(event.name());
			REQUESTS.put("subscribe:" + event.name(), new Request(Type.subscribe, event));
			REQUESTS.put("unsubscribe:" + event.name(), new Request(Type.unsubscribe, event));
			REQUESTS.put(event.messageName, new Request(Type.event, event));
		}
		CAPABILITIES = Map.of(
			"commands", Map.copyOf(commands),
			"events", Set.copyOf(events),
			"maxAsyncRequests", MAX_ASYNC_REQUESTS,
			"maxAsyncRequestsPerSender", MAX_ASYNC_REQUESTS_PER_SENDER
		);
	}

	/**
	 * Internal result ownership; only JDK Function/Runnable interfaces cross the plugin boundary.
	 */
	@RequiredArgsConstructor
	static final class AsyncResult {
		final Map<String, Object> data;
		@Nullable
		final Runnable cleanup;
	}

	private final Object retentionLock = new Object();
	// Bound idle storage as well as outstanding requests. Callbacks never change peer identity.
	private final Map<String, ArrayDeque<Release>> releasePools = new HashMap<>();

	private final class ResultLease {
		final Map<String, Release> peers = new HashMap<>();
		final String sender;
		final Command command;
		Object id;
		AsyncResult result;
		Runnable inputRelease;
		int remaining;
		boolean delivering = true;

		ResultLease(Outbound message) {
			sender = message.sender;
			command = message.command;
			id = message.id;
			result = message.result;
			inputRelease = message.inputRelease;
		}

		void cleanup() {
			try {
				cleanupResult(sender, command, id, result, inputRelease);
			} finally {
				id = null;
				result = null;
				inputRelease = null;
			}
		}
	}

	private final class Release implements Runnable {
		final String peer;
		ResultLease lease; // Guarded by retentionLock; null after release, until reused for this peer.

		Release(String peer) {
			this.peer = peer;
		}

		@Override
		public void run() {
			ResultLease released;
			boolean cleanup;
			synchronized (retentionLock) {
				released = lease;
				if (released == null)
					return;
				lease = null;
				cleanup = --released.remaining == 0 && !released.delivering;
				if (!released.delivering)
					recycleRelease(this);
			}
			if (cleanup)
				released.cleanup();
		}
	}

	// Called under retentionLock. Released callbacks remain associated with their original peer forever.
	private void recycleRelease(Release release) {
		ArrayDeque<Release> pool = releasePools.get(release.peer);
		if (pool == null) {
			if (releasePools.size() >= MAX_ASYNC_REQUESTS_PER_SENDER)
				return;
			pool = new ArrayDeque<>();
			releasePools.put(release.peer, pool);
		}
		if (pool.size() < 4)
			pool.addFirst(release);
	}

	private final class Outbound implements Function<String, Runnable> {
		final Map<String, Object> envelope = new HashMap<>();
		final PluginMessage message;
		Thread deliveringThread;
		String sender;
		Command command;
		Object id;
		AsyncResult result;
		Runnable inputRelease;
		ResultLease lease;

		Outbound(String name) {
			envelope.put("sender", SELF);
			envelope.put("target", null);
			envelope.put("id", null);
			envelope.put("data", null);
			envelope.put("retain", null);
			envelope.put("ownership", null);
			message = new PluginMessage(NAMESPACE, name, Collections.unmodifiableMap(envelope));
		}

		@Override
		public Runnable apply(String peer) {
			if (Thread.currentThread() != deliveringThread || command == null)
				throw new IllegalStateException("Retain the result synchronously during its delivery");
			if (peer == null || peer.isEmpty() || BROADCAST.equals(peer))
				throw new IllegalArgumentException("Expected a nonempty peer ID other than '*'");
			synchronized (retentionLock) {
				if (lease == null)
					lease = new ResultLease(this);
				Release release = lease.peers.get(peer);
				if (release == null) {
					ArrayDeque<Release> pool = releasePools.get(peer);
					release = pool == null ? null : pool.pollFirst();
					if (release == null)
						release = new Release(peer);
					release.lease = lease;
					lease.peers.put(peer, release);
					lease.remaining++;
				}
				return release;
			}
		}

		void finishDelivery() {
			deliveringThread = null;
			if (lease == null) {
				cleanupResult(sender, command, id, result, inputRelease);
				return;
			}
			boolean cleanup;
			synchronized (retentionLock) {
				lease.delivering = false;
				// Do not reuse an early-released callback until all listeners finish this delivery.
				for (Release release : lease.peers.values()) {
					if (release.lease == null)
						recycleRelease(release);
				}
				lease.peers.clear();
				cleanup = lease.remaining == 0;
			}
			if (cleanup)
				lease.cleanup();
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

	/**
	 * True once admitted calls and shutdown notification have finished.
	 */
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
		resourcePacks.clear();
	}

	public boolean hasSubscriberFor(Event event) {
		return !subscriptions.get(event).subscribers.isEmpty();
	}

	/**
	 * Broadcast once if any plugin has expressed interest.
	 */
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
		if (id != null &&
			!(id instanceof Integer) &&
			!(id instanceof Long) &&
			(!(id instanceof String) || ((String) id).isEmpty())
		) {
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
				// Events from peers are supported, but we do not currently do anything with these.
				break;
			case command:
				Command command = (Command) request.operation;
				if (!isAsync(command) && command.requiresClientThread && !client.isClientThread()) {
					fail(sender, Error.protocol, id, name, command + " must be called on the client thread");
					assert false : command + " must be called on the client thread";
					return;
				}
				if (isAsync(command) && id == null) {
					fail(sender, Error.protocol, null, name, "Asynchronous commands require an id to associate with the response");
					return;
				}
				handleCommand(requestSession, sender, command, id, data, envelope);
				break;
			default:
				throw new IllegalStateException("Unsupported request type: " + request.type);
		}
	}

	private void setSubscribed(String sender, Event event, boolean subscribe) {
		HdSubscriptionChanged change = subscriptions.get(event);
		boolean changed = subscribe ? change.subscribers.add(sender) : change.subscribers.remove(sender);
		if (changed)
			eventBus.post(change);
	}

	private void handleCommand(
		Session session,
		String sender,
		Command command,
		@Nullable Object id,
		Map<String, Object> data,
		Map<String, Object> envelope
	) {
		Runnable release = null;
		boolean reserved = false;
		try {
			if (isAsync(command)) {
				if (!reserveAsync(sender)) {
					fail(sender, Error.busy, id, command.requestName, "Too many outstanding async requests or retained results");
					return;
				}
				reserved = true;
				Map<String, Object> inputs = data;
				if (retainsInputs(command)) {
					var retained = retainInputs(data, envelope);
					inputs = retained.data;
					release = retained.release;
				}
				Runnable completionRelease = release;
				executeAsync(sender, command, inputs)
					.whenComplete((value, ex) -> {
						boolean admitted = enter(session);
						boolean delivered = false;
						try {
							if (admitted) {
								if (ex == null) {
									delivered = true; // send owns cleanup even if a listener throws.
									send(
										sender, command.resultName, id, value == null ? Map.of() : value.data,
										command, value, completionRelease
									);
								} else {
									complete(sender, command, id, null, ex);
								}
							}
						} catch (Exception failure) {
							log.warn("Unable to deliver API completion for {} from {} (id={})", command, sender, id, failure);
						} finally {
							try {
								if (!delivered)
									cleanupResult(sender, command, id, value, completionRelease);
							} finally {
								if (admitted)
									leave(session);
							}
						}
					});
				release = null; // Completion now owns the lease, including when it ran inline.
				reserved = false;
			} else {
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

	private static final class RetainedInputs {
		Map<String, Object> data;
		Runnable release;
	}

	private static RetainedInputs retainInputs(Map<String, Object> data, Map<String, Object> envelope) {
		// The contract describes incoming command data, not the eventual result.
		String inputOwnership = argument(envelope, "ownership", String.class, true);
		if (inputOwnership == null)
			inputOwnership = "copy";
		if (!inputOwnership.equals("copy") && !inputOwnership.equals("transfer") && !inputOwnership.equals("borrow"))
			throw new IllegalArgumentException("Expected ownership to be copy, transfer or borrow");
		if (envelope.containsKey("release"))
			throw new IllegalArgumentException("Use ownership=borrow with a retain function returning a release callback");
		@SuppressWarnings("unchecked")
		Function<String, Runnable> retainInputs = argument(envelope, "retain", Function.class, true);
		if (inputOwnership.equals("borrow") == (retainInputs == null))
			throw new IllegalArgumentException("ownership=borrow requires retain; other ownership modes must omit it");
		Object target = envelope.get("target");
		if (inputOwnership.equals("transfer") && target != null && !SELF.equals(target))
			throw new IllegalArgumentException("Transferred data requires a single recipient");
		var retained = new RetainedInputs();
		retained.data = data;
		switch (inputOwnership) {
			case "copy":
				retained.data = ApiData.copy(data);
				break;
			case "transfer":
				break;
			case "borrow":
				retained.release = retainInputs.apply(SELF);
				if (retained.release == null)
					throw new IllegalArgumentException("retain must acquire the data and return a release callback");
				break;
			default:
				throw new IllegalStateException("Unhandled ownership: " + inputOwnership);
		}
		return retained;
	}

	private void cleanupResult(String sender, Command command, Object id, AsyncResult result, Runnable inputRelease) {
		try {
			if (result != null && result.cleanup != null)
				result.cleanup.run();
		} catch (Exception failure) {
			log.warn("Unable to release API result for {} from {} (id={})", command, sender, id, failure);
		} finally {
			try {
				releaseInputs(sender, command, id, inputRelease);
			} finally {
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
	 * Without this flag, executeAsync must finish reading inputs before returning its future.
	 */
	boolean retainsInputs(Command command) {
		return command.retainsInputs;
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
				Number skyCover = argument(data, "skyCover", Number.class, true);
				Number fade = argument(data, "fade", Number.class, true);
				pluginAtmosphere.setFog(
					sender,
					argument(data, "depth", Number.class, false).floatValue(),
					argument(data, "color", Color.class, true),
					argument(data, "nightColor", Color.class, true),
					groundFog == null ? 0 : groundFog.floatValue(),
					skyCover == null ? 0 : skyCover.floatValue(),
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
			case setResourcePacks: {
				String overlay = argument(data, "overlay", String.class, true);
				Boolean tzhaarReskin = argument(data, "tzhaarReskin", Boolean.class, true);
				List<?> disabled = argument(data, "disabledMaterials", List.class, true);
				Set<String> names = new HashSet<>();
				if (disabled != null) {
					for (Object name : disabled) {
						if (!(name instanceof String) || ((String) name).isEmpty())
							throw new IllegalArgumentException("disabledMaterials must contain nonempty texture names");
						names.add(((String) name).toLowerCase(Locale.ROOT));
					}
				}
				if (resourcePacks.setOverlay(sender, overlay, Boolean.TRUE.equals(tzhaarReskin), names))
					eventBus.post(new PluginResourcePackRegistry.PluginResourcePacksChanged());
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
		send(target, name, id, data, null, null, null);
	}

	private void send(
		String target, String name, @Nullable Object id, Map<String, Object> data,
		@Nullable Command command, @Nullable AsyncResult result, @Nullable Runnable inputRelease
	) {
		var pools = outbound.get();
		var pool = pools.computeIfAbsent(name, k -> new ArrayDeque<>());
		Outbound message = pool.pollFirst();
		if (message == null)
			message = new Outbound(name);
		message.envelope.put("target", target);
		message.envelope.put("id", id);
		message.envelope.put("data", data);
		message.envelope.put("retain", command == null ? null : message);
		message.envelope.put("ownership", command == null ? "copy" : "borrow");
		message.sender = target;
		message.command = command;
		message.id = id;
		message.result = result;
		message.inputRelease = inputRelease;
		message.deliveringThread = Thread.currentThread();
		try {
			eventBus.post(message.message);
		} finally {
			try {
				if (command != null)
					message.finishDelivery();
			} finally {
				// Do not retain another plugin's objects in the thread-local pool.
				message.envelope.put("target", null);
				message.envelope.put("id", null);
				message.envelope.put("data", null);
				message.envelope.put("retain", null);
				message.envelope.put("ownership", null);
				message.deliveringThread = null;
				message.sender = null;
				message.command = null;
				message.id = null;
				message.result = null;
				message.inputRelease = null;
				message.lease = null;
				if (pool.size() < 4)
					pool.addFirst(message);
			}
		}
	}
}
