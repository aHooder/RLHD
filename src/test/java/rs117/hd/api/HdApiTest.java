package rs117.hd.api;

import com.google.inject.Guice;
import java.awt.Color;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import net.runelite.api.*;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.PluginMessage;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import rs117.hd.model.PluginModelRegistry;
import rs117.hd.scene.PluginAtmosphereRegistry;
import rs117.hd.scene.PluginResourcePackRegistry;
import rs117.hd.scene.environments.Environment;
import rs117.hd.utils.ColorUtils;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class HdApiTest {
	/**
	 * Adds test-only behavior: "throw" makes any command throw, "later" leaves ping's result pending until the test
	 * completes it, and pingIsAsync makes ping count as asynchronous.
	 */
	public static class TestHdApi extends HdApi {
		final List<CompletableFuture<HdApi.AsyncResult>> pending = new CopyOnWriteArrayList<>();
		volatile boolean pingIsAsync;
		boolean pingRetainsInputs = true;
		volatile Runnable beforeExecute;
		final List<Map<String, Object>> asyncInputs = new CopyOnWriteArrayList<>();

		@Override
		boolean isAsync(Command command) {
			return command == Command.ping ? pingIsAsync : super.isAsync(command);
		}

		@Override
		boolean retainsInputs(Command command) {
			return command == Command.ping ? pingRetainsInputs : super.retainsInputs(command);
		}

		@Override
		Map<String, Object> execute(String sender, Command command, Map<String, Object> data) {
			Runnable before = beforeExecute;
			if (before != null)
				before.run();
			if (data.containsKey("throw"))
				throw new IllegalStateException("thrown on purpose");
			return super.execute(sender, command, data);
		}

		@Override
		CompletableFuture<HdApi.AsyncResult> executeAsync(String sender, Command command, Map<String, Object> data) {
			if (command == Command.pingAsync)
				return super.executeAsync(sender, command, data);
			asyncInputs.add(data);
			if (command == Command.ping && data.containsKey("later")) {
				var future = new CompletableFuture<HdApi.AsyncResult>();
				pending.add(future);
				return future;
			}
			return CompletableFuture.completedFuture(new HdApi.AsyncResult(execute(sender, command, data), null));
		}
	}

	/**
	 * Records what 117 HD sends to other plugins, and its subscription changes.
	 */
	public static class Inbox {
		final List<PluginMessage> messages = new CopyOnWriteArrayList<>();
		int resourcePackChanges;
		final List<HdSubscriptionChanged> subscriptionChanges = new CopyOnWriteArrayList<>();

		@Subscribe
		public void onPluginMessage(PluginMessage message) {
			if (HdApi.NAMESPACE.equals(message.getNamespace()) && HdApi.SELF.equals(message.getData().get("sender")))
				messages.add(snapshot(message));
		}

		@Subscribe
		public void onHdSubscriptionChanged(HdSubscriptionChanged event) {
			subscriptionChanges.add(new HdSubscriptionChanged(event.event, Set.copyOf(event.subscribers)));
		}

		@Subscribe
		public void onPluginResourcePacksChanged(PluginResourcePackRegistry.PluginResourcePacksChanged event) {
			resourcePackChanges++;
		}

		PluginMessage only() {
			assertEquals("Expected exactly one message, got " + messages, 1, messages.size());
			return messages.get(0);
		}
	}

	private final List<Throwable> busErrors = new CopyOnWriteArrayList<>();
	private EventBus eventBus;
	private Client client;
	private ScheduledExecutorService executor;
	private final List<Runnable> asyncTasks = new CopyOnWriteArrayList<>();
	private TestHdApi api;
	private PluginModelRegistry registry;
	private PluginAtmosphereRegistry fogRegistry;
	private PluginResourcePackRegistry resourcePacks;
	private Inbox inbox;

	@Before
	public void setUp() {
		eventBus = new EventBus(busErrors::add);
		client = mock(Client.class);
		when(client.isClientThread()).thenReturn(true);
		executor = mock(ScheduledExecutorService.class);
		org.mockito.Mockito.doAnswer(invocation -> {
			asyncTasks.add(invocation.getArgument(0));
			return null;
		}).when(executor).execute(org.mockito.ArgumentMatchers.any(Runnable.class));
		var injector = Guice.createInjector(binder -> {
			binder.bind(EventBus.class).toInstance(eventBus);
			binder.bind(Client.class).toInstance(client);
			binder.bind(ScheduledExecutorService.class).toInstance(executor);
		});
		api = injector.getInstance(TestHdApi.class);
		registry = injector.getInstance(PluginModelRegistry.class);
		fogRegistry = injector.getInstance(PluginAtmosphereRegistry.class);
		resourcePacks = injector.getInstance(PluginResourcePackRegistry.class);
		inbox = new Inbox();
		eventBus.register(inbox);
		api.startUp();
		inbox.messages.clear();
	}

	@After
	public void tearDown() {
		api.shutDown();
		assertTrue("The EventBus swallowed exceptions: " + busErrors, busErrors.isEmpty());
	}

	private void post(String namespace, String name) {
		post(namespace, name, Map.of());
	}

	private void post(String namespace, String name, Map<String, Object> data) {
		if (data.containsKey("later"))
			api.pingIsAsync = true;
		eventBus.post(request(namespace, name, data));
	}

	private static String from(String sender) {
		return HdApi.NAMESPACE + ":" + sender;
	}

	private static String to(String target) {
		return HdApi.NAMESPACE + ":" + HdApi.SELF + ":" + target;
	}

	// Compact fixture notation only. Every posted message uses the new envelope, not a legacy wire format.
	static PluginMessage request(String address, String operation, Map<String, Object> data) {
		String prefix = HdApi.NAMESPACE + ":";
		if (!address.startsWith(prefix))
			return new PluginMessage(address, operation, data);
		String[] route = address.substring(prefix.length()).split(":", 2);
		String[] name = operation.split(":", 3);
		Map<String, Object> envelope = new HashMap<>();
		envelope.put("sender", route[0]);
		if (route.length > 1)
			envelope.put("target", route[1]);
		if (name.length > 2)
			envelope.put("id", name[2]);
		envelope.put("data", data);
		return new PluginMessage(HdApi.NAMESPACE, name.length > 2 ? name[0] + ":" + name[1] : operation, envelope);
	}

	static PluginMessage snapshot(PluginMessage message) {
		Map<String, Object> envelope = new HashMap<>(message.getData());
		envelope.put("data", new HashMap<>(payload(message)));
		return new PluginMessage(message.getNamespace(), message.getName(), envelope);
	}

	static String route(PluginMessage message) {
		return message.getNamespace() + ":" + message.getData().get("sender") + ":" + message.getData().get("target");
	}

	static String messageName(PluginMessage message) {
		Object id = message.getData().get("id");
		return message.getName() + (id == null ? "" : ":" + id);
	}

	@SuppressWarnings("unchecked")
	static Map<String, Object> payload(PluginMessage message) {
		return (Map<String, Object>) message.getData().getOrDefault("data", Map.of());
	}

	private static Model model() {
		Model model = mock(Model.class);
		when(model.getVertexNormalsX()).thenReturn(new int[0]);
		return model;
	}

	private static Environment area(float fogDepth, float groundFogOpacity) {
		Environment area = Environment.DEFAULT.copy();
		area.fogDepth = fogDepth;
		area.groundFogOpacity = groundFogOpacity;
		return area;
	}

	/**
	 * The environment a transition into the area heads for, with plugin fog added.
	 */
	private Environment withFog(Environment area) {
		Environment to = area.copy();
		fogRegistry.applyTo(area.copy(), to, true);
		return to;
	}

	@Test
	public void resourcePacksCopyInputsAndClearOnlyTheirSender() {
		var disabled = new ArrayList<>(List.of("STONE"));
		post(from("a"), "command:setResourcePacks", Map.of("disabledMaterials", disabled, "tzhaarReskin", true));
		disabled.clear();
		assertTrue(resourcePacks.isMaterialDisabled("stone"));
		assertTrue(resourcePacks.isTzhaarReskin());
		post(from("b"), "command:setResourcePacks", Map.of("disabledMaterials", List.of("wood")));
		post(from("a"), "command:setResourcePacks");
		assertFalse(resourcePacks.isMaterialDisabled("stone"));
		assertTrue(resourcePacks.isMaterialDisabled("wood"));
		assertFalse(resourcePacks.isTzhaarReskin());
		assertTrue(inbox.messages.isEmpty());
		assertEquals(3, inbox.resourcePackChanges);
		post(from("a"), "command:setResourcePacks");
		assertEquals(3, inbox.resourcePackChanges);
		api.shutDown();
		assertFalse(resourcePacks.isMaterialDisabled("wood"));
	}

	@Test
	public void invalidResourcePackInputLeavesPreviousSettingsIntact() {
		post(from("a"), "command:setResourcePacks", Map.of("disabledMaterials", List.of("stone")));
		post(from("a"), "command:setResourcePacks:bad", Map.of("disabledMaterials", List.of(123)));
		assertEquals("error:protocol:bad", messageName(inbox.only()));
		assertTrue(resourcePacks.isMaterialDisabled("stone"));
	}

	@Test
	public void startupAndShutdownAreSentToEveryone() {
		api.shutDown();
		api.startUp();
		assertEquals(2, inbox.messages.size());
		assertEquals(to("*"), route(inbox.messages.get(0)));
		assertEquals("event:shutdown", messageName(inbox.messages.get(0)));
		assertEquals(to("*"), route(inbox.messages.get(1)));
		assertEquals("event:startup", messageName(inbox.messages.get(1)));
	}

	@Test
	public void synchronousCommandIsAnsweredBeforePostReturns() {
		post(from("a"), "command:ping:1");
		var reply = inbox.only();
		assertEquals(to("a"), route(reply));
		assertEquals("result:ping:1", messageName(reply));
	}

	@Test
	public void messageIdMayContainColons() {
		post(from("a"), "command:ping:x:y");
		assertEquals("result:ping:x:y", messageName(inbox.only()));
	}

	@Test
	public void synchronousResultNeedsNoMessageId() {
		post(from("a"), "command:ping");
		assertEquals("result:ping", messageName(inbox.only()));
	}

	@Test
	public void commandsWithoutResultAreOnlyAnsweredOnFailure() {
		post(from("a"), "command:setObjectId:1", Map.of("models", new Model[0], "objectId", 1));
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void asynchronousCommandWithResultNeedsMessageId() {
		api.pingIsAsync = true;
		post(from("a"), "command:ping", Map.of("later", true));
		assertEquals("error:protocol", messageName(inbox.only()));
		assertTrue("The command shouldn't have run", api.pending.isEmpty());

		inbox.messages.clear();
		post(from("a") + ":*", "command:ping");
		assertEquals("error:protocol", messageName(inbox.only()));
		inbox.messages.clear();

		post(from("a"), "command:ping:1", Map.of("later", true));
		assertTrue(inbox.messages.isEmpty());
		api.pending.get(0).complete(new HdApi.AsyncResult(Map.of(), null));
		assertEquals("result:ping:1", messageName(inbox.only()));
	}

	@Test
	public void asynchronousCommandIsAnsweredWhenItCompletes() {
		post(from("a"), "command:ping:1", Map.of("later", true));
		assertTrue(inbox.messages.isEmpty());
		assertEquals(1, api.pending.size());

		api.pending.get(0).complete(new HdApi.AsyncResult(Map.of("value", 42), null));
		var reply = inbox.only();
		assertEquals(to("a"), route(reply));
		assertEquals("result:ping:1", messageName(reply));
		assertEquals(42, payload(reply).get("value"));
	}

	@Test
	public void asynchronousCommandsAreAnsweredSeparately() {
		post(from("a"), "command:ping:1", Map.of("later", true));
		post(from("b"), "command:ping:2", Map.of("later", true));
		api.pending.get(1).complete(new HdApi.AsyncResult(Map.of(), null));
		api.pending.get(0).complete(new HdApi.AsyncResult(Map.of(), null));
		assertEquals(2, inbox.messages.size());
		assertEquals(to("b"), route(inbox.messages.get(0)));
		assertEquals("result:ping:2", messageName(inbox.messages.get(0)));
		assertEquals(to("a"), route(inbox.messages.get(1)));
		assertEquals("result:ping:1", messageName(inbox.messages.get(1)));
	}

	@Test
	public void asynchronousCommandCompletedOnAnotherThreadIsAnswered() throws InterruptedException {
		post(from("a"), "command:ping:1", Map.of("later", true));
		var thread = new Thread(() -> api.pending.get(0).complete(new HdApi.AsyncResult(Map.of(), null)));
		thread.start();
		thread.join();
		assertEquals("result:ping:1", messageName(inbox.only()));
	}

	@Test
	public void asynchronousFailureIsAnsweredWithAnException() {
		post(from("a"), "command:ping:1", Map.of("later", true));
		api.pending.get(0).completeExceptionally(new IllegalStateException("failed later"));
		var reply = inbox.only();
		assertEquals("error:exception:1", messageName(reply));
		assertTrue(((String) payload(reply).get("message")).contains("failed later"));
	}

	@Test
	public void throwingCommandIsAnsweredWithAnExceptionEvenWithoutMessageId() {
		post(from("a"), "command:setObjectId", Map.of("models", new Model[0], "objectId", 1, "throw", true));
		var reply = inbox.only();
		assertEquals(to("a"), route(reply));
		assertEquals("error:exception", messageName(reply));
		assertTrue(((String) payload(reply).get("message")).contains("thrown on purpose"));
	}

	@Test
	public void malformedMessagesAreAnsweredWithProtocolErrors() {
		String[] names = { "", "command", "command:", "nonsense:ping", "command:nonsense", "subscribe:nonsense", "event:nonsense" };
		for (String name : names) {
			inbox.messages.clear();
			post(from("a"), name);
			var reply = inbox.only();
			assertEquals(name, to("a"), route(reply));
			assertTrue(name, messageName(reply).startsWith("error:protocol"));
			assertNotNull(name, payload(reply).get("message"));
		}
	}

	@Test
	public void errorKeepsTheMessageId() {
		post(from("a"), "command:nonsense:7");
		assertEquals("error:protocol:7", messageName(inbox.only()));
		assertEquals("command:nonsense", payload(inbox.only()).get("request"));
	}

	@Test
	public void capabilitiesListsSupportedOperations() {
		post(from("a"), "command:capabilities:1");
		var reply = inbox.only();
		assertEquals("result:capabilities:1", messageName(reply));
		var commands = (Map<?, ?>) payload(reply).get("commands");
		assertEquals(Map.of("async", false, "result", true, "clientThread", false, "retainsInputs", false), commands.get("ping"));
		assertTrue(commands.containsKey("capabilities"));
		assertEquals(Set.of("startup", "shutdown", "minimap"), payload(reply).get("events"));
	}

	@Test
	public void minimapIsBroadcastOnceForMultipleSubscribers() {
		post(from("a"), "subscribe:minimap");
		post(from("b"), "subscribe:minimap");
		assertTrue(api.hasSubscriberFor(HdApi.Event.minimap));
		api.sendEvent(HdApi.Event.minimap, Map.of("sceneOffset", 40));
		var message = inbox.only();
		assertEquals("event:minimap", message.getName());
		assertEquals("*", message.getData().get("target"));
		assertEquals("copy", message.getData().get("ownership"));
		inbox.messages.clear();
		post(from("a"), "unsubscribe:minimap");
		assertTrue(api.hasSubscriberFor(HdApi.Event.minimap));
		post(from("b"), "unsubscribe:minimap");
		api.sendEvent(HdApi.Event.minimap, Map.of());
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void missingSenderIsReportedToEveryone() {
		post(HdApi.NAMESPACE + ":", "command:ping");
		var reply = inbox.only();
		assertEquals(to("*"), route(reply));
		assertEquals("error:protocol", messageName(reply));
	}

	@Test
	public void broadcastCommandsReturnErrorsToTheirSender() {
		post(from("a") + ":*", "command:nonsense:7");
		assertEquals(to("a"), route(inbox.only()));
		assertEquals("error:protocol:7", messageName(inbox.only()));
		inbox.messages.clear();
		post(from("a") + ":*", "command:setFog:8", Map.of("depth", -2));
		assertEquals(to("a"), route(inbox.only()));
		assertEquals("error:protocol:8", messageName(inbox.only()));
	}

	@Test
	public void messagesForOthersAndOwnMessagesAreIgnored() {
		post(from("a") + ":b", "command:ping:1");
		post(from("a") + ":117hd:extra", "command:ping:1");
		post("117hd:v2.0:a", "command:ping:1");
		post("other", "command:ping:1");
		assertTrue(inbox.messages.isEmpty());

		// Looks like 117 HD's own message, so the inbox records it, but it isn't answered
		post(to("a"), "command:ping:1");
		assertEquals("command:ping:1", messageName(inbox.only()));

		inbox.messages.clear();

		post(from("a") + ":117hd", "command:ping:1");
		assertEquals("result:ping:1", messageName(inbox.only()));
	}

	@Test
	public void pluginsCanMessageEachOtherThroughTheApiNamespace() {
		List<PluginMessage> received = new CopyOnWriteArrayList<>();
		var subscriber = eventBus.register(PluginMessage.class, message -> {
			if (route(message).equals(from("a") + ":b") || route(message).equals(from("a") + ":*"))
				received.add(snapshot(message));
		}, 0);
		post(from("a") + ":b", "event:hello", Map.of("value", 1));
		post(from("a") + ":c", "event:hello");
		post(from("a") + ":*", "event:hello");
		eventBus.unregister(subscriber);

		assertEquals(2, received.size());
		assertEquals(1, payload(received.get(0)).get("value"));
		assertEquals("error:protocol", messageName(inbox.only()));
	}

	@Test
	public void subscriptionsAreTrackedPerSender() {
		post(from("a"), "subscribe:startup");
		post(from("a"), "subscribe:startup");
		post(from("b"), "subscribe:startup");
		assertTrue(api.hasSubscriberFor(HdApi.Event.startup));
		assertFalse(api.hasSubscriberFor(HdApi.Event.shutdown));

		api.sendEvent(HdApi.Event.startup, Map.of("value", 1));
		assertEquals(to("*"), route(inbox.only()));
		assertEquals("event:startup", messageName(inbox.only()));
		assertEquals(1, payload(inbox.only()).get("value"));

		post(from("a"), "unsubscribe:startup");
		assertTrue(api.hasSubscriberFor(HdApi.Event.startup));
		inbox.messages.clear();
		api.sendEvent(HdApi.Event.startup, Map.of());
		assertEquals(to("*"), route(inbox.only()));

		post(from("b"), "unsubscribe:startup");
		post(from("b"), "unsubscribe:startup");
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
	}

	@Test
	public void subscriptionChangesArePostedOnlyForRealChanges() {
		post(from("a"), "subscribe:startup");
		post(from("a"), "subscribe:startup");
		post(from("b"), "subscribe:startup");
		post(from("a"), "unsubscribe:startup");
		post(from("b"), "unsubscribe:startup");
		post(from("b"), "unsubscribe:startup");
		List<Set<String>> expected = List.of(Set.of("a"), Set.of("a", "b"), Set.of("b"), Set.of());
		assertEquals(expected.size(), inbox.subscriptionChanges.size());
		for (int i = 0; i < expected.size(); i++) {
			assertSame(HdApi.Event.startup, inbox.subscriptionChanges.get(i).event);
			assertEquals(expected.get(i), inbox.subscriptionChanges.get(i).subscribers);
		}
	}

	@Test
	public void incomingEventsAreNotRedispatched() {
		var received = new java.util.concurrent.atomic.AtomicInteger();
		var listener = eventBus.register(PluginMessage.class, message -> {
			if (message.getName().equals("event:startup"))
				received.incrementAndGet();
		}, 0);
		try {
			post(from("a"), "event:startup", Map.of("value", 1));
			assertEquals(1, received.get());
			assertTrue(inbox.messages.isEmpty());
		} finally {
			eventBus.unregister(listener);
		}
	}

	@Test
	public void setObjectIdAssignsAndClears() {
		Model a = model();
		Model b = model();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a, b, null }, "objectId", 123));
		assertTrue(inbox.messages.isEmpty());
		assertEquals(123, registry.getObjectId(a));
		assertEquals(123, registry.getObjectId(b));
		assertEquals(-1, registry.getObjectId(model()));

		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(-1, registry.getObjectId(a));
		assertEquals(123, registry.getObjectId(b));
	}

	@Test
	public void setObjectIdRejectsBadArguments() {
		List<Map<String, Object>> cases = List.of(
			Map.of(),
			Map.of("models", new Model[0]),
			Map.of("objectId", 1),
			Map.of("models", model(), "objectId", 1),
			Map.of("models", new Model[0], "objectId", "1"),
			Map.of("models", new Model[0], "objectId", 1, "uvModel", new Model[0])
		);
		for (var data : cases) {
			inbox.messages.clear();
			post(from("a"), "command:setObjectId:1", data);
			var reply = inbox.only();
			assertEquals(data.toString(), "error:protocol:1", messageName(reply));
			assertTrue(((String) payload(reply).get("message")).startsWith("setObjectId: "));
		}
	}

	@Test
	public void sendersCanOnlyClearTheirOwnModels() {
		Model a = model();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1));
		post(from("b"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(1, registry.getObjectId(a));

		// The last assignment wins, and is then the new owner's to clear
		post(from("b"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 2));
		assertEquals(2, registry.getObjectId(a));
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(2, registry.getObjectId(a));
		post(from("b"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", -1));
		assertEquals(-1, registry.getObjectId(a));
	}

	@Test
	public void setUnlitMarksAndClears() {
		Model a = model();
		Model b = model();
		post(from("a"), "command:setUnlit", Map.of("models", new Model[] { a, b, null }, "unlit", true));
		assertTrue(inbox.messages.isEmpty());
		assertTrue(registry.isUnlit(a));
		assertTrue(registry.isUnlit(b));
		assertFalse(registry.isUnlit(model()));
		assertEquals(-1, registry.getObjectId(a));
		assertSame(a, registry.getUvModel(a));
		assertNull(registry.getNormals(a));

		post(from("b"), "command:setUnlit", Map.of("models", new Model[] { a }, "unlit", false));
		assertTrue("Only the sender's own can be cleared", registry.isUnlit(a));
		post(from("a"), "command:setUnlit", Map.of("models", new Model[] { a }, "unlit", false));
		assertFalse(registry.isUnlit(a));
		assertTrue(registry.isUnlit(b));
		post(from("a"), "command:setUnlit", Map.of("models", new Model[] { b }, "unlit", false));
		assertFalse(registry.isUnlit(b));
	}

	@Test
	public void setUnlitAndSetObjectIdReplaceEachOther() {
		Model a = model();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1));
		assertFalse(registry.isUnlit(a));
		post(from("a"), "command:setUnlit", Map.of("models", new Model[] { a }, "unlit", true));
		assertTrue(registry.isUnlit(a));
		assertEquals(-1, registry.getObjectId(a));
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 2));
		assertFalse(registry.isUnlit(a));
		assertEquals(2, registry.getObjectId(a));
	}

	@Test
	public void setUnlitRejectsBadArguments() {
		List<Map<String, Object>> cases = List.of(
			Map.of(),
			Map.of("models", new Model[0]),
			Map.of("unlit", true),
			Map.of("models", model(), "unlit", true),
			Map.of("models", new Model[0], "unlit", "true")
		);
		for (var data : cases) {
			inbox.messages.clear();
			post(from("a"), "command:setUnlit:1", data);
			var reply = inbox.only();
			assertEquals(data.toString(), "error:protocol:1", messageName(reply));
			assertTrue(((String) payload(reply).get("message")).startsWith("setUnlit: "));
		}
	}

	@Test
	public void uvModelIsOnlyUsedWhenItMatches() {
		Model posed = model();
		Model rest = model();
		Model other = model();
		when(posed.getVerticesCount()).thenReturn(3);
		when(posed.getFaceCount()).thenReturn(1);
		when(rest.getVerticesCount()).thenReturn(3);
		when(rest.getFaceCount()).thenReturn(1);
		when(other.getVerticesCount()).thenReturn(4);
		when(other.getFaceCount()).thenReturn(2);
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { posed, other }, "objectId", 1, "uvModel", rest));
		assertSame(rest, registry.getUvModel(posed));
		assertSame(other, registry.getUvModel(other));
		Model unregistered = model();
		assertSame(unregistered, registry.getUvModel(unregistered));
	}

	@Test
	public void smoothNormalsAreWorkedOutForModelsWithoutNormals() {
		Model model = mock(Model.class);
		when(model.getVerticesCount()).thenReturn(3);
		when(model.getFaceCount()).thenReturn(1);
		when(model.getVerticesX()).thenReturn(new float[] { 0, 0, 128 });
		when(model.getVerticesY()).thenReturn(new float[] { 0, 0, 0 });
		when(model.getVerticesZ()).thenReturn(new float[] { 0, 128, 0 });
		when(model.getFaceIndices1()).thenReturn(new int[] { 0 });
		when(model.getFaceIndices2()).thenReturn(new int[] { 1 });
		when(model.getFaceIndices3()).thenReturn(new int[] { 2 });
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { model }, "objectId", 1));

		int[][] normals = registry.getNormals(model);
		assertNotNull(normals);
		assertArrayEquals(new int[] { 0, 0, 0 }, normals[0]);
		assertArrayEquals(new int[] { 2048, 2048, 2048 }, normals[1]);
		assertArrayEquals(new int[] { 0, 0, 0 }, normals[2]);

		Model withNormals = model();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { withNormals }, "objectId", 1));
		assertNull(registry.getNormals(withNormals));
	}

	@Test
	public void setFogRaisesTheAreasFogAndClears() {
		Color grey = new Color(0x9AA0A8);
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", grey, "groundFog", 0.5));
		assertTrue(inbox.messages.isEmpty());
		Environment fogged = withFog(area(10, .2f));
		assertEquals(30, fogged.fogDepth, 0);
		assertEquals(.5f, fogged.groundFogOpacity, 0);
		assertEquals(1, fogged.pluginFogAmount, 0);
		assertArrayEquals(ColorUtils.rgb(grey), fogged.getPluginFogColor(), 0);

		post(from("a"), "command:setFog", Map.of("depth", -1));
		Environment cleared = withFog(area(10, .2f));
		assertEquals(10, cleared.fogDepth, 0);
		assertEquals(.2f, cleared.groundFogOpacity, 0);
		assertEquals(0, cleared.pluginFogAmount, 0);
	}

	@Test
	public void setFogNeverLowersTheAreasFog() {
		post(from("a"), "command:setFog", Map.of("depth", 20.5f, "groundFog", 0.3));
		Environment fogged = withFog(area(50, .85f));
		assertEquals(50, fogged.fogDepth, 0);
		assertEquals(.85f, fogged.groundFogOpacity, 0);
	}

	@Test
	public void setFogWithoutColorKeepsTheAreasColor() {
		post(from("a"), "command:setFog", Map.of("depth", 30));
		Environment fogged = withFog(area(10, 0));
		assertEquals(30, fogged.fogDepth, 0);
		assertEquals(0, fogged.pluginFogAmount, 0);
	}

	@Test
	public void setFogCanBringItsOwnNightColor() {
		Color day = new Color(0x8A9099);
		Color night = new Color(0x222426);
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", day, "nightColor", night));
		assertTrue(inbox.messages.isEmpty());
		Environment from = area(0, 0);
		Environment to = from.copy();
		fogRegistry.applyTo(from, to, true);
		assertArrayEquals(ColorUtils.rgb(day), to.getPluginFogColor(), 0);
		assertArrayEquals(ColorUtils.rgb(night), to.getPluginFogNightColor(), 0);
		assertEquals(1, to.pluginFogNightAmount, 0);
		// Fading in from none starts from the new color, like by day
		assertArrayEquals(ColorUtils.rgb(night), from.getPluginFogNightColor(), 0);
		assertEquals(1, from.pluginFogNightAmount, 0);

		// Fading out keeps it
		post(from("a"), "command:setFog", Map.of("depth", -1));
		Environment cleared = area(0, 0);
		fogRegistry.applyTo(to.copy(), cleared, true);
		assertEquals(0, cleared.pluginFogAmount, 0);
		assertArrayEquals(ColorUtils.rgb(night), cleared.getPluginFogNightColor(), 0);
		assertEquals(1, cleared.pluginFogNightAmount, 0);
	}

	@Test
	public void fogWithoutANightColorTakesTheAreas() {
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.RED));
		assertEquals(0, withFog(area(0, 0)).pluginFogNightAmount, 0);

		// Both colors come from the same fog
		post(from("b"), "command:setFog", Map.of("depth", 20, "color", Color.BLUE, "nightColor", Color.GREEN));
		assertEquals(0, withFog(area(0, 0)).pluginFogNightAmount, 0);
		post(from("b"), "command:setFog", Map.of("depth", 40, "color", Color.BLUE, "nightColor", Color.GREEN));
		assertEquals(1, withFog(area(0, 0)).pluginFogNightAmount, 0);
		assertArrayEquals(ColorUtils.rgb(Color.GREEN), withFog(area(0, 0)).getPluginFogNightColor(), 0);
	}

	@Test
	public void setFogOnlyCoversTheSkyWhenAsked() {
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.RED));
		assertEquals(0, withFog(area(10, 0)).pluginSkyCover, 0);
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.RED, "skyCover", 0.6));
		assertTrue(inbox.messages.isEmpty());
		assertEquals(.6f, withFog(area(10, 0)).pluginSkyCover, 0);

		// The most cover wins, also from shallower fog
		post(from("b"), "command:setFog", Map.of("depth", 5, "skyCover", 0.9f));
		assertEquals(.9f, withFog(area(10, 0)).pluginSkyCover, 0);
		post(from("b"), "command:setFog", Map.of("depth", -1));
		assertEquals(.6f, withFog(area(10, 0)).pluginSkyCover, 0);

		// The sky is there with fog turned off too
		Environment to = area(10, 0);
		fogRegistry.applyTo(area(10, 0), to, false);
		assertEquals(.6f, to.pluginSkyCover, 0);
		assertEquals(10, to.fogDepth, 0);

		post(from("a"), "command:setFog", Map.of("depth", -1));
		assertEquals(0, withFog(area(10, 0)).pluginSkyCover, 0);
	}

	@Test
	public void skyCoverFadesWithTheRest() {
		post(from("a"), "command:setFog", Map.of("depth", 30, "skyCover", 0.8));
		Environment from = area(0, 0);
		Environment to = withFog(area(0, 0));
		assertEquals(.4f, area(0, 0).interpolate(from, to, .5f).pluginSkyCover, 1e-6f);
	}

	@Test
	public void setFogRejectsImpossibleSkyCover() {
		for (Object cover : new Object[] { -0.1, 1.1, Float.NaN, "1" }) {
			inbox.messages.clear();
			post(from("a"), "command:setFog:1", Map.of("depth", 30, "skyCover", cover));
			assertEquals("error:protocol:1", messageName(inbox.only()));
		}
		assertEquals(0, withFog(area(0, 0)).pluginSkyCover, 0);
	}

	@Test
	public void pluginFogIsLeftOutWhenNotEnabled() {
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.RED, "groundFog", 1));
		Environment area = area(10, .2f);
		Environment to = area.copy();
		fogRegistry.applyTo(area.copy(), to, false);
		assertEquals(10, to.fogDepth, 0);
		assertEquals(.2f, to.groundFogOpacity, 0);
		assertEquals(0, to.pluginFogAmount, 0);
	}

	@Test
	public void deepestFogWinsAndSendersOnlyClearTheirOwn() {
		post(from("a"), "command:setFog", Map.of("depth", 20, "color", Color.RED, "groundFog", 0.7));
		post(from("b"), "command:setFog", Map.of("depth", 40));
		post(from("c"), "command:setFog", Map.of("depth", 10, "color", Color.BLUE));
		Environment fogged = withFog(area(0, 0));
		assertEquals(40, fogged.fogDepth, 0);
		assertEquals(.7f, fogged.groundFogOpacity, 0);
		// The deepest fog with a color sets the color
		assertArrayEquals(ColorUtils.rgb(Color.RED), fogged.getPluginFogColor(), 0);

		post(from("c"), "command:setFog", Map.of("depth", 30, "color", Color.BLUE));
		assertArrayEquals(ColorUtils.rgb(Color.BLUE), withFog(area(0, 0)).getPluginFogColor(), 0);

		post(from("a"), "command:setFog", Map.of("depth", -1));
		post(from("b"), "command:setFog", Map.of("depth", -1));
		fogged = withFog(area(0, 0));
		assertEquals(30, fogged.fogDepth, 0);
		assertEquals(0, fogged.groundFogOpacity, 0);
	}

	@Test
	public void equallyDeepFogTakesTheColorOfTheSenderWhichSortsFirst() {
		post(from("z"), "command:setFog", Map.of("depth", 20, "color", Color.BLUE));
		post(from("a"), "command:setFog", Map.of("depth", 20, "color", Color.RED));
		assertArrayEquals(ColorUtils.rgb(Color.RED), withFog(area(0, 0)).getPluginFogColor(), 0);
	}

	@Test
	public void fogColorFadesInFromItselfAndOutKeepingIt() {
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.RED));
		// Fading in from no plugin fog starts from the new color, so it doesn't pass through black
		Environment from = area(0, 0);
		Environment to = from.copy();
		fogRegistry.applyTo(from, to, true);
		assertArrayEquals(ColorUtils.rgb(Color.RED), from.getPluginFogColor(), 0);
		assertEquals(0, from.pluginFogAmount, 0);

		// Fading out keeps the color, so only the amount changes
		post(from("a"), "command:setFog", Map.of("depth", -1));
		Environment fadeFrom = to.copy();
		Environment fadeTo = area(0, 0);
		fogRegistry.applyTo(fadeFrom, fadeTo, true);
		assertEquals(0, fadeTo.pluginFogAmount, 0);
		assertArrayEquals(ColorUtils.rgb(Color.RED), fadeTo.getPluginFogColor(), 0);
	}

	@Test
	public void fogChangesAreCounted() {
		int changes = fogRegistry.getChanges();
		post(from("a"), "command:setFog", Map.of("depth", 30));
		assertEquals(changes + 1, fogRegistry.getChanges());
		post(from("b"), "command:setFog", Map.of("depth", -1));
		post(from("b"), "command:setFog", Map.of("depth", -1));
		assertEquals("Clearing fog which isn't there changes nothing", changes + 1, fogRegistry.getChanges());
		post(from("a"), "command:setFog", Map.of("depth", -1));
		assertEquals(changes + 2, fogRegistry.getChanges());
	}

	@Test
	public void fogChangesAskForTheirFadeLength() {
		post(from("a"), "command:setFog", Map.of("depth", 30));
		assertEquals("Without a fade, the usual length", -1, fogRegistry.getFade(), 0);
		post(from("a"), "command:setFog", Map.of("depth", 30, "fade", 10));
		assertEquals(10, fogRegistry.getFade(), 0);
		post(from("a"), "command:setFog", Map.of("depth", -1, "fade", 2.5));
		assertEquals(2.5f, fogRegistry.getFade(), 0);
		post(from("a"), "command:setFog", Map.of("depth", 30, "fade", 0));
		assertEquals(0, fogRegistry.getFade(), 0);
		post(from("a"), "command:setFog", Map.of("depth", -1));
		assertEquals(-1, fogRegistry.getFade(), 0);

		// Clearing fog which isn't there changes nothing, so asks for no fade either
		post(from("b"), "command:setFog", Map.of("depth", 30, "fade", 10));
		post(from("a"), "command:setFog", Map.of("depth", -1, "fade", 5));
		assertEquals(10, fogRegistry.getFade(), 0);
		// A rejected change asks for nothing
		post(from("b"), "command:setFog", Map.of("depth", -2, "fade", 5));
		assertEquals(10, fogRegistry.getFade(), 0);
	}

	@Test
	public void setLightDimsAndClears() {
		post(from("a"), "command:setLight", Map.of("directional", 0.4, "ambient", 0.7f, "fade", 10));
		assertTrue(inbox.messages.isEmpty());
		Environment dimmed = withFog(area(0, 0));
		assertEquals(.4f, dimmed.pluginDirectionalScale, 1e-6f);
		assertEquals(.7f, dimmed.pluginAmbientScale, 1e-6f);
		assertEquals(10, fogRegistry.getFade(), 0);

		post(from("a"), "command:setLight", Map.of("ambient", 0.5));
		dimmed = withFog(area(0, 0));
		assertEquals("Left out means unchanged", 1, dimmed.pluginDirectionalScale, 0);
		assertEquals(.5f, dimmed.pluginAmbientScale, 0);

		post(from("a"), "command:setLight", Map.of("fade", 5));
		Environment cleared = withFog(area(0, 0));
		assertEquals(1, cleared.pluginDirectionalScale, 0);
		assertEquals(1, cleared.pluginAmbientScale, 0);
		assertEquals(5, fogRegistry.getFade(), 0);
	}

	@Test
	public void darkestLightWinsAndAppliesWithoutFog() {
		post(from("a"), "command:setLight", Map.of("directional", 0.3, "ambient", 0.9));
		post(from("b"), "command:setLight", Map.of("directional", 0.6, "ambient", 0.5));
		post(from("c"), "command:setLight", Map.of("directional", 0.95, "ambient", 0.8));
		post(from("d"), "command:setLight", Map.of("directional", 0.9, "ambient", 0.95));
		Environment area = area(10, 0);
		Environment to = area.copy();
		fogRegistry.applyTo(area.copy(), to, false);
		assertEquals(.3f, to.pluginDirectionalScale, 1e-6f);
		assertEquals(.5f, to.pluginAmbientScale, 1e-6f);
		assertEquals(10, to.fogDepth, 0);

		post(from("a"), "command:setLight", Map.of());
		Environment dimmed = withFog(area(0, 0));
		assertEquals(.6f, dimmed.pluginDirectionalScale, 1e-6f);
		assertEquals(.5f, dimmed.pluginAmbientScale, 1e-6f);
	}

	@Test
	public void dimmingFadesWithTheEnvironment() {
		post(from("a"), "command:setLight", Map.of("directional", 0.2, "ambient", 0.6));
		Environment from = area(0, 0);
		Environment to = from.copy();
		fogRegistry.applyTo(from, to, true);
		Environment halfway = from.copy().interpolate(from, to, .5f);
		assertEquals(.6f, halfway.pluginDirectionalScale, 1e-6f);
		assertEquals(.8f, halfway.pluginAmbientScale, 1e-6f);
	}

	@Test
	public void setLightRejectsBadArguments() {
		List<Map<String, Object>> cases = List.of(
			Map.of("directional", -0.1),
			Map.of("directional", 1.1),
			Map.of("ambient", Float.NaN),
			Map.of("ambient", "0.5"),
			Map.of("directional", 0.5, "fade", 61),
			Map.of("directional", 1, "ambient", 1, "fade", -2)
		);
		for (var data : cases) {
			inbox.messages.clear();
			post(from("a"), "command:setLight:1", data);
			var reply = inbox.only();
			assertEquals(data.toString(), "error:protocol:1", messageName(reply));
			assertTrue(((String) payload(reply).get("message")).startsWith("setLight: "));
		}
		assertEquals(1, withFog(area(0, 0)).pluginAmbientScale, 0);
	}

	@Test
	public void onlyColoredFogAddsHaze() {
		Environment area = area(6.5f, 0);
		assertEquals(0, PluginAtmosphereRegistry.getHaze(withFog(area)), 0);
		post(from("a"), "command:setFog", Map.of("depth", 30));
		assertEquals("No color to show", 0, PluginAtmosphereRegistry.getHaze(withFog(area)), 0);
		post(from("a"), "command:setFog", Map.of("depth", 30, "color", Color.GRAY));
		assertEquals(.95f, PluginAtmosphereRegistry.getHaze(withFog(area)), .001f);
		// Never entirely opaque, since that would take an infinite density
		post(from("a"), "command:setFog", Map.of("depth", 1000, "color", Color.GRAY));
		float density = PluginAtmosphereRegistry.addHaze(new float[3], 0, new float[3], PluginAtmosphereRegistry.getHaze(withFog(area)));
		assertTrue("Density " + density, density < 10);
	}

	@Test
	public void hazeTintsTheHorizonEvenlyAsItFades() {
		float[] black = { 0, 0, 0 };
		float[] white = { 1, 1, 1 };
		for (float ownDensity : new float[] { 0, .065f, 3 }) {
			for (float haze = 0; haze < .96f; haze += .05f) {
				float[] fog = black.clone();
				float density = PluginAtmosphereRegistry.addHaze(fog, ownDensity, white, haze);
				assertTrue("Never thins the sky's own haze", density >= ownDensity);
				// What's seen at the horizon, where the shader hides 1 - exp(-density) of the sky
				float seen = fog[0] * (1 - (float) Math.exp(-density));
				assertEquals("Haze " + haze + " over " + ownDensity, haze, seen, .01f);
			}
		}
	}

	@Test
	public void setFogRejectsBadArguments() {
		List<Map<String, Object>> cases = List.of(
			Map.of(),
			Map.of("depth", "30"),
			Map.of("depth", -2),
			Map.of("depth", Float.NaN),
			Map.of("depth", Double.POSITIVE_INFINITY),
			Map.of("depth", 30, "groundFog", 1.5),
			Map.of("depth", 30, "groundFog", -0.1),
			Map.of("depth", 30, "groundFog", "0.5"),
			Map.of("depth", 30, "color", "grey"),
			Map.of("depth", 30, "fade", -0.5),
			Map.of("depth", 30, "fade", 61),
			Map.of("depth", 30, "fade", Float.NaN),
			Map.of("depth", 30, "fade", "10"),
			Map.of("depth", -1, "fade", 61),
			Map.of("depth", 30, "color", 0x9AA0A8)
		);
		for (var data : cases) {
			inbox.messages.clear();
			post(from("a"), "command:setFog:1", data);
			var reply = inbox.only();
			assertEquals(data.toString(), "error:protocol:1", messageName(reply));
			assertTrue(((String) payload(reply).get("message")).startsWith("setFog: "));
		}
		assertEquals(0, withFog(area(0, 0)).fogDepth, 0);
	}

	@Test
	public void modelsAPluginNeverClearsCanStillBeCollected() throws InterruptedException {
		var forgotten = new WeakReference<>(registerUnreferencedModel());
		for (int i = 0; i < 50 && forgotten.get() != null; i++) {
			System.gc();
			Thread.sleep(10);
		}
		assertNull("The registry kept a model alive which its plugin forgot to clear", forgotten.get());
	}

	private Model registerUnreferencedModel() {
		// Mockito keeps the last mock it was called on, so these are plain proxies
		Model model = plainModel();
		Model rest = plainModel();
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { model }, "objectId", 1, "uvModel", rest));
		assertEquals(1, registry.getObjectId(model));
		return model;
	}

	/**
	 * A model whose methods return zero, false or null, made without Mockito.
	 */
	static Model plainModel() {
		return (Model) Proxy.newProxyInstance(Model.class.getClassLoader(), new Class<?>[] { Model.class }, (proxy, method, args) -> {
			switch (method.getName()) {
				case "equals":
					return proxy == args[0];
				case "hashCode":
					return System.identityHashCode(proxy);
				case "toString":
					return "Model@" + Integer.toHexString(System.identityHashCode(proxy));
			}
			Class<?> type = method.getReturnType();
			if (type == boolean.class)
				return false;
			if (type.isPrimitive() && type != void.class)
				return Array.get(Array.newInstance(type, 1), 0);
			return null;
		});
	}

	@Test
	public void messagesAfterShutdownAreIgnored() {
		Model a = model();
		api.shutDown();
		// Even direct calls must not accept new requests after shutdown.
		api.onPluginMessage(request(from("a"), "subscribe:startup", Map.of()));
		api.onPluginMessage(request(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1)));
		api.onPluginMessage(request(from("a"), "command:setFog", Map.of("depth", 40, "fade", 10)));
		api.onPluginMessage(request(from("a"), "command:setLight", Map.of("ambient", 0.5)));
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));

		api.startUp();
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
		assertEquals(-1, registry.getObjectId(a));
		assertEquals(0, withFog(area(0, 0)).fogDepth, 0);
		assertEquals(1, withFog(area(0, 0)).pluginAmbientScale, 0);
		assertEquals(-1, fogRegistry.getFade(), 0);
	}

	@Test
	public void shutDownClearsEverythingAndStopsListening() {
		Model a = model();
		post(from("a"), "subscribe:startup");
		post(from("a"), "command:setObjectId", Map.of("models", new Model[] { a }, "objectId", 1));
		post(from("a"), "command:setFog", Map.of("depth", 40));

		api.shutDown();
		assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
		assertEquals(-1, registry.getObjectId(a));
		assertEquals(0, withFog(area(0, 0)).fogDepth, 0);

		inbox.messages.clear();
		post(from("a"), "command:ping:1");
		assertTrue(inbox.messages.isEmpty());
		api.startUp();
	}
	@Test
	public void fixedEnvelopeSupportsReusingIncomingMessages() {
		Map<String, Object> envelope = new HashMap<>();
		envelope.put("sender", "a");
		envelope.put("id", 1L);
		PluginMessage request = new PluginMessage(HdApi.NAMESPACE, "command:ping", envelope);
		eventBus.post(request);
		PluginMessage first = inbox.only();
		assertEquals(HdApi.NAMESPACE, first.getNamespace());
		assertEquals("result:ping", first.getName());
		assertEquals("a", first.getData().get("target"));
		assertEquals(1L, first.getData().get("id"));
		envelope.put("sender", "b");
		envelope.put("id", 2L);
		inbox.messages.clear();
		eventBus.post(request);
		assertEquals("b", inbox.only().getData().get("target"));
		assertEquals(2L, inbox.only().getData().get("id"));
		assertEquals("a", first.getData().get("target"));
	}

	@Test
	public void nestedRepliesDoNotOverwriteOuterEnvelopeAndSequentialRepliesReuseIt() {
		List<PluginMessage> identities = new java.util.ArrayList<>();
		var listener = eventBus.register(PluginMessage.class, message -> {
			if (!HdApi.SELF.equals(message.getData().get("sender")) || !message.getName().equals("result:ping"))
				return;
			identities.add(message);
			if ("outer".equals(message.getData().get("id"))) {
				post(from("b"), "command:ping:inner");
				assertEquals("outer", message.getData().get("id"));
				assertEquals("a", message.getData().get("target"));
				try {
					message.getData().put("target", "corrupted");
					throw new AssertionError("Outgoing envelopes must be read-only");
				} catch (UnsupportedOperationException expected) {
					// Only HD may update a borrowed envelope.
				}
			}
		}, 10);
		try {
			post(from("a"), "command:ping:outer");
			post(from("a"), "command:ping:next");
			assertEquals(3, identities.size());
			assertTrue(identities.get(0) != identities.get(1));
			assertSame(identities.get(0), identities.get(2));
			assertNull(identities.get(0).getData().get("data"));
			assertNull(identities.get(0).getData().get("target"));
		} finally {
			eventBus.unregister(listener);
		}
	}

	@Test
	public void nestedSubscriptionChangesObserveCurrentState() {
		var listener = eventBus.register(
			HdSubscriptionChanged.class, change -> {
			if (change.subscribers.equals(Set.of("a")))
				post(from("b"), "subscribe:startup");
		}, 10);
		try {
			post(from("a"), "subscribe:startup");
			assertEquals(2, inbox.subscriptionChanges.size());
			assertEquals(Set.of("a", "b"), inbox.subscriptionChanges.get(0).subscribers);
			assertEquals(Set.of("a", "b"), inbox.subscriptionChanges.get(1).subscribers);
		} finally {
			eventBus.unregister(listener);
		}
	}

	@Test
	public void subscriptionListenerCanWaitForAnotherThreadToSubscribe() {
		var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
		var listener = eventBus.register(
			HdSubscriptionChanged.class, change -> {
			if (!change.subscribers.equals(Set.of("a")))
				return;
			try {
				worker.submit(() -> post(from("b"), "subscribe:startup")).get(2, java.util.concurrent.TimeUnit.SECONDS);
			} catch (Exception ex) {
				throw new AssertionError("Subscription callbacks must not hold the registry lock", ex);
			}
		}, 10);
		try {
			post(from("a"), "subscribe:startup");
			assertEquals(Set.of("a", "b"), inbox.subscriptionChanges.get(1).subscribers);
		} finally {
			eventBus.unregister(listener);
			worker.shutdownNow();
		}
	}

	@Test
	public void oldAsyncResultsAreIgnoredAfterRestart() {
		post(from("a"), "command:ping:old", Map.of("later", true));
		api.shutDown();
		api.startUp();
		inbox.messages.clear();
		api.pending.get(0).complete(new HdApi.AsyncResult(Map.of("value", 42), null));
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void asyncCommandWithoutRetentionReadsInputsDirectly() {
		api.pingIsAsync = true;
		api.pingRetainsInputs = false;
		var data = Map.<String, Object>of("value", new Object());
		var envelope = new HashMap<>(request(from("a"), "command:ping:1", data).getData());
		envelope.put("ownership", "borrow");
		envelope.put("retain", (java.util.function.Function<String, Runnable>) peer -> {
			throw new AssertionError("Read-only processing must not acquire a lease");
		});
		eventBus.post(new PluginMessage(HdApi.NAMESPACE, "command:ping", envelope));
		assertSame(data, api.asyncInputs.get(0));
		assertEquals("result:ping:1", messageName(inbox.only()));
	}

	@Test
	public void asyncArgumentsAreSnapshottedBeforePostReturns() {
		Map<String, Object> data = new HashMap<>();
		data.put("later", true);
		data.put("value", 1);
		post(from("a"), "command:ping:1", data);
		data.put("value", 2);
		assertEquals(1, api.asyncInputs.get(0).get("value"));
	}

	@Test
	public void asyncCopyIsolatesNestedDataAndPreservesAliases() {
		int[] values = { 1, 2 };
		Map<String, Object> data = new HashMap<>();
		data.put("later", true);
		data.put("values", values);
		data.put("nested", List.of(values));
		data.put("self", data);
		post(from("a"), "command:ping:1", data);
		values[0] = 9;
		var copy = api.asyncInputs.get(0);
		assertArrayEquals(new int[] { 1, 2 }, (int[]) copy.get("values"));
		assertSame(copy.get("values"), ((List<?>) copy.get("nested")).get(0));
		assertSame(copy, copy.get("self"));
	}

	@Test
	public void asyncTransferUsesInputsDirectly() {
		api.pingIsAsync = true;
		var data = new HashMap<String, Object>();
		data.put("later", true);
		var envelope = new HashMap<>(request(from("a"), "command:ping:1", data).getData());
		envelope.put("ownership", "transfer");
		eventBus.post(new PluginMessage(HdApi.NAMESPACE, "command:ping", envelope));
		assertSame(data, api.asyncInputs.get(0));
	}

	@Test
	public void transferToMultiplePeersIsNotExecuted() {
		api.pingIsAsync = true;
		for (Object target : new Object[] { List.of("117hd", "b"), new String[] { "117hd", "b" } }) {
			var envelope = new HashMap<>(request(from("a"), "command:ping:1", Map.of("later", true)).getData());
			envelope.put("ownership", "transfer");
			envelope.put("target", target);
			eventBus.post(new PluginMessage(HdApi.NAMESPACE, "command:ping", envelope));
			assertTrue(api.pending.isEmpty());
			assertTrue(api.asyncInputs.isEmpty());
		}
	}

	@Test
	public void asyncOwnershipRejectsUnsafeContractsBeforeScheduling() {
		api.pingIsAsync = true;
		var data = Map.<String, Object>of("later", true);
		for (String ownership : new String[] { "unknown", "borrow", "transfer" }) {
			inbox.messages.clear();
			var envelope = new HashMap<>(request(from("a"), "command:ping:1", data).getData());
			envelope.put("ownership", ownership);
			envelope.put("target", "*");
			eventBus.post(new PluginMessage(HdApi.NAMESPACE, "command:ping", envelope));
			assertEquals("error:protocol:1", messageName(inbox.only()));
			assertTrue(api.pending.isEmpty());
		}
		inbox.messages.clear();
		post(from("a"), "command:ping:1", Map.of("later", true, "unsupported", new Object()));
		assertEquals("error:protocol:1", messageName(inbox.only()));
		assertTrue(api.pending.isEmpty());
	}

	@Test
	public void repliesNeverProduceErrorLoops() {
		eventBus.post(new PluginMessage(HdApi.NAMESPACE, "error:protocol", Map.of()));
		eventBus.post(new PluginMessage(HdApi.NAMESPACE, "result:ping", Map.of("sender", "a", "target", "*")));
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void eventsWithoutSubscribersAreNotPosted() {
		api.sendEvent(HdApi.Event.startup, Map.of());
		assertTrue(inbox.messages.isEmpty());
	}
	@Test
	public void shutdownDrainsAdmittedMutationsBeforeRestart() throws Exception {
		var entered = new java.util.concurrent.CountDownLatch(1);
		var resume = new java.util.concurrent.CountDownLatch(1);
		var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
		api.beforeExecute = () -> {
			entered.countDown();
			try {
				assertTrue(resume.await(2, java.util.concurrent.TimeUnit.SECONDS));
			} catch (InterruptedException ex) {
				throw new AssertionError(ex);
			}
		};
		try {
			var call = worker.submit(() -> post(from("a"), "command:setFog", Map.of("depth", 50)));
			assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
			api.shutDown();
			api.startUp();
			post(from("a"), "subscribe:startup");
			assertTrue(inbox.messages.isEmpty());
			resume.countDown();
			call.get(2, java.util.concurrent.TimeUnit.SECONDS);
			assertEquals(0, withFog(area(0, 0)).fogDepth, 0);
			assertFalse(api.hasSubscriberFor(HdApi.Event.startup));
			assertEquals(2, inbox.messages.size());
			assertEquals("event:shutdown", inbox.messages.get(0).getName());
			assertEquals("event:startup", inbox.messages.get(1).getName());
		} finally {
			api.beforeExecute = null;
			resume.countDown();
			worker.shutdownNow();
		}
	}

	@Test
	public void nestedShutdownWaitsForReplyDeliveryToFinish() {
		var listener = eventBus.register(PluginMessage.class, message -> {
			if (message.getName().equals("result:ping")) {
				api.shutDown();
				api.startUp();
			}
		}, 10);
		try {
			post(from("a"), "command:ping:1");
			assertEquals(3, inbox.messages.size());
			assertEquals("result:ping", inbox.messages.get(0).getName());
			assertEquals("event:shutdown", inbox.messages.get(1).getName());
			assertEquals("event:startup", inbox.messages.get(2).getName());
		} finally {
			eventBus.unregister(listener);
		}
	}

	@Test
	public void resetIsNotSupported() {
		post(from("a"), "command:reset:1");
		assertEquals("error:protocol:1", messageName(inbox.only()));
	}

	@Test
	public void asyncPingRetainsInputsUntilAfterReplyDelivery() {
		var references = new java.util.concurrent.atomic.AtomicInteger(1);
		int[] values = { 1, 2, 3 };
		var envelope = new HashMap<>(request(from("a"), "command:pingAsync:1", Map.of("values", values)).getData());
		envelope.put("ownership", "borrow");
		envelope.put("retain", (java.util.function.Function<String, Runnable>) peer -> {
			assertEquals("117hd", peer);
			references.incrementAndGet();
			return references::decrementAndGet;
		});
		var listener = eventBus.register(PluginMessage.class, message -> {
			if (message.getName().equals("result:pingAsync")) {
				assertEquals(1, references.get());
				assertSame(values, payload(message).get("values"));
				assertEquals("borrow", message.getData().get("ownership"));
			}
		}, 10);
		try {
			eventBus.post(new PluginMessage(HdApi.NAMESPACE, "command:pingAsync", envelope));
			assertEquals(2, references.get());
			references.decrementAndGet(); // Caller releases its reference after post returns.
			assertTrue(inbox.messages.isEmpty());
			asyncTasks.remove(0).run();
			assertEquals("result:pingAsync:1", messageName(inbox.only()));
			assertEquals(0, references.get());
		} finally {
			eventBus.unregister(listener);
		}
	}

	@Test
	public void asyncPingReleasesInputsAfterRestartWithoutReplying() {
		var references = new java.util.concurrent.atomic.AtomicInteger();
		var envelope = new HashMap<>(request(from("a"), "command:pingAsync:1", Map.of()).getData());
		envelope.put("ownership", "borrow");
		envelope.put("retain", (java.util.function.Function<String, Runnable>) peer -> {
			assertEquals("117hd", peer);
			references.incrementAndGet();
			return references::decrementAndGet;
		});
		eventBus.post(new PluginMessage(HdApi.NAMESPACE, "command:pingAsync", envelope));
		assertEquals(1, references.get());
		api.shutDown();
		api.startUp();
		inbox.messages.clear();
		asyncTasks.remove(0).run();
		assertEquals(0, references.get());
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void rejectedAsyncSchedulingReleasesInputs() {
		org.mockito.Mockito.doThrow(new java.util.concurrent.RejectedExecutionException("rejected"))
			.when(executor).execute(org.mockito.ArgumentMatchers.any(Runnable.class));
		var retains = new java.util.concurrent.atomic.AtomicInteger();
		var releases = new java.util.concurrent.atomic.AtomicInteger();
		var envelope = new HashMap<>(request(from("a"), "command:pingAsync:1", Map.of()).getData());
		envelope.put("ownership", "borrow");
		envelope.put("retain", (java.util.function.Function<String, Runnable>) peer -> {
			retains.incrementAndGet();
			return releases::incrementAndGet;
		});
		eventBus.post(new PluginMessage(HdApi.NAMESPACE, "command:pingAsync", envelope));
		assertEquals(1, retains.get());
		assertEquals(1, releases.get());
		assertEquals("error:exception:1", messageName(inbox.only()));
	}

	@Test
	public void failedAsyncExecutionReleasesInputs() {
		api.pingIsAsync = true;
		var releases = new java.util.concurrent.atomic.AtomicInteger();
		var envelope = new HashMap<>(request(from("a"), "command:ping:1", Map.of("later", true)).getData());
		envelope.put("ownership", "borrow");
		envelope.put("retain", (java.util.function.Function<String, Runnable>) peer -> releases::incrementAndGet);
		eventBus.post(new PluginMessage(HdApi.NAMESPACE, "command:ping", envelope));
		api.pending.get(0).completeExceptionally(new IllegalArgumentException("invalid"));
		assertEquals(1, releases.get());
		assertEquals("error:protocol:1", messageName(inbox.only()));
	}

	@Test
	public void modelCommandsRejectWrongThreadAndAssertWhenEnabled() {
		when(client.isClientThread()).thenReturn(false);
		try {
			try {
				api.onPluginMessage(request(from("a"), "command:setUnlit", Map.of("models", new Model[0], "unlit", true)));
				assertFalse(HdApi.class.desiredAssertionStatus());
			} catch (AssertionError expected) {
				assertTrue(HdApi.class.desiredAssertionStatus());
			}
			assertEquals("error:protocol", messageName(inbox.only()));
		} finally {
			when(client.isClientThread()).thenReturn(true);
		}
	}

	@Test
	public void asyncResultsAreReleasedUnlessExplicitlyRetained() {
		api.pingIsAsync = true;
		var cleaned = new java.util.concurrent.atomic.AtomicInteger();
		post(from("a"), "command:ping:1", Map.of("later", true));
		api.pending.get(0).complete(new HdApi.AsyncResult(Map.of(), cleaned::incrementAndGet));
		assertEquals(1, cleaned.get());

		var release = new java.util.concurrent.atomic.AtomicReference<Runnable>();
		var otherRelease = new java.util.concurrent.atomic.AtomicReference<Runnable>();
		var listener = eventBus.register(PluginMessage.class, message -> {
			if (message.getName().equals("result:ping")) {
				@SuppressWarnings("unchecked")
				var retain = (java.util.function.Function<String, Runnable>) message.getData().get("retain");
				release.set(retain.apply("a"));
				assertSame(release.get(), retain.apply("a"));
				otherRelease.set(retain.apply("b"));
			}
		}, 10);
		try {
			post(from("a"), "command:ping:2", Map.of("later", true));
			api.pending.get(1).complete(new HdApi.AsyncResult(Map.of(), cleaned::incrementAndGet));
			assertEquals(1, cleaned.get());
			release.get().run();
			release.get().run();
			assertEquals(1, cleaned.get());
			otherRelease.get().run();
			assertEquals(2, cleaned.get());
		} finally {
			eventBus.unregister(listener);
		}
	}

	@Test
	public void undeliveredAsyncResultsAreCleanedUp() {
		post(from("a"), "command:ping:old", Map.of("later", true));
		api.shutDown();
		api.startUp();
		inbox.messages.clear();
		var cleaned = new java.util.concurrent.atomic.AtomicInteger();
		api.pending.get(0).complete(new HdApi.AsyncResult(Map.of(), cleaned::incrementAndGet));
		assertEquals(1, cleaned.get());
		assertTrue(inbox.messages.isEmpty());
	}

	@Test
	public void asyncLimitRejectsBeforeRetainingAndSurvivesRestart() {
		post(from("a"), "command:capabilities");
		int limit = (Integer) payload(inbox.only()).get("maxAsyncRequestsPerSender");
		inbox.messages.clear();
		for (int i = 0; i < limit; i++)
			post(from("a"), "command:ping:" + i, Map.of("later", true));
		api.shutDown();
		api.startUp();
		inbox.messages.clear();
		var retained = new java.util.concurrent.atomic.AtomicInteger();
		var envelope = new HashMap<>(request(from("a"), "command:ping:overflow", Map.of("later", true)).getData());
		envelope.put("ownership", "borrow");
		envelope.put("retain", (java.util.function.Function<String, Runnable>) peer -> {
			retained.incrementAndGet();
			return () -> {};
		});
		eventBus.post(new PluginMessage(HdApi.NAMESPACE, "command:ping", envelope));
		assertEquals("error:busy:overflow", messageName(inbox.only()));
		assertEquals(0, retained.get());
		api.pending.get(0).complete(new HdApi.AsyncResult(Map.of(), null));
		inbox.messages.clear();
		eventBus.post(new PluginMessage(HdApi.NAMESPACE, "command:ping", envelope));
		assertEquals(1, retained.get());
		assertTrue(inbox.messages.isEmpty());
		for (var pending : api.pending)
			pending.complete(new HdApi.AsyncResult(Map.of(), null));
	}

	@Test
	public void defaultResultCleanupFinishesBeforeShutdownNotification() {
		var cleaned = new java.util.concurrent.atomic.AtomicBoolean();
		var listener = eventBus.register(PluginMessage.class, message -> {
			if (message.getName().equals("result:ping")) {
				api.shutDown();
			} else if (message.getName().equals("event:shutdown")) {
				assertTrue(cleaned.get());
			}
		}, 10);
		try {
			post(from("a"), "command:ping:1", Map.of("later", true));
			api.pending.get(0).complete(new HdApi.AsyncResult(Map.of(), () -> cleaned.set(true)));
			assertTrue(api.isStopped());
			assertTrue(cleaned.get());
		} finally {
			eventBus.unregister(listener);
		}
	}

	@Test
	public void subscriptionNoticeAndSetAreReused() {
		var notices = new java.util.ArrayList<HdSubscriptionChanged>();
		var listener = eventBus.register(HdSubscriptionChanged.class, notices::add, 0);
		try {
			post(from("a"), "subscribe:startup");
			post(from("a"), "unsubscribe:startup");
			assertEquals(2, notices.size());
			assertSame(notices.get(0), notices.get(1));
			assertTrue(notices.get(0).subscribers.isEmpty());
		} finally {
			eventBus.unregister(listener);
		}
	}

	@Test
	public void retainedFunctionCannotAcquireAfterDelivery() {
		api.pingIsAsync = true;
		var saved = new java.util.concurrent.atomic.AtomicReference<java.util.function.Function<String, Runnable>>();
		var listener = eventBus.register(PluginMessage.class, message -> {
			if (message.getName().equals("result:ping")) {
				@SuppressWarnings("unchecked")
				var retain = (java.util.function.Function<String, Runnable>) message.getData().get("retain");
				saved.set(retain);
			}
		}, 0);
		try {
			post(from("a"), "command:ping:1", Map.of("later", true));
			api.pending.get(0).complete(new HdApi.AsyncResult(Map.of(), null));
			try {
				saved.get().apply("a");
				throw new AssertionError("Late retention must not resurrect released data");
			} catch (IllegalStateException expected) {
				// The callback is intentionally still reachable, but the result has expired.
			}
		} finally {
			eventBus.unregister(listener);
		}
	}

	@Test
	public void releaseCallbacksAreReusedOnlyForTheSamePeerAfterRelease() {
		api.pingIsAsync = true;
		var releases = new java.util.ArrayList<Runnable>();
		var other = new java.util.concurrent.atomic.AtomicReference<Runnable>();
		var cleaned = new java.util.concurrent.atomic.AtomicInteger();
		var listener = eventBus.register(PluginMessage.class, message -> {
			if (!message.getName().equals("result:ping"))
				return;
			@SuppressWarnings("unchecked")
			var retain = (java.util.function.Function<String, Runnable>) message.getData().get("retain");
			releases.add(retain.apply("a"));
			if (releases.size() == 3)
				other.set(retain.apply("b"));
		}, 0);
		try {
			for (int i = 0; i < 2; i++) {
				post(from("a"), "command:ping:" + i, Map.of("later", true));
				api.pending.get(i).complete(new HdApi.AsyncResult(Map.of(), cleaned::incrementAndGet));
			}
			assertTrue(releases.get(0) != releases.get(1));
			releases.get(0).run();
			assertEquals(1, cleaned.get());
			post(from("a"), "command:ping:2", Map.of("later", true));
			api.pending.get(2).complete(new HdApi.AsyncResult(Map.of(), cleaned::incrementAndGet));
			assertSame(releases.get(0), releases.get(2));
			assertTrue(releases.get(2) != other.get());
			// Misusing the old callback can release a's new lease, but cannot release b's lease.
			releases.get(0).run();
			releases.get(0).run();
			assertEquals(1, cleaned.get());
			other.get().run();
			assertEquals(2, cleaned.get());
			releases.get(1).run();
			assertEquals(3, cleaned.get());
		} finally {
			eventBus.unregister(listener);
		}
	}

	@Test
	public void unretainedResultsDoNotAllocateLeaseState() throws Exception {
		api.pingIsAsync = true;
		var dispatchers = new java.util.ArrayList<Object>();
		var listener = eventBus.register(PluginMessage.class, message -> {
			if (message.getName().equals("result:ping"))
				dispatchers.add(message.getData().get("retain"));
		}, 0);
		try {
			for (int i = 0; i < 2; i++) {
				post(from("a"), "command:ping:" + i, Map.of("later", true));
				api.pending.get(i).complete(new HdApi.AsyncResult(Map.of(), null));
			}
			assertSame(dispatchers.get(0), dispatchers.get(1));
			var poolsField = HdApi.class.getDeclaredField("releasePools");
			poolsField.setAccessible(true);
			assertTrue(((Map<?, ?>) poolsField.get(api)).isEmpty());
		} finally {
			eventBus.unregister(listener);
		}
	}

	@Test
	public void earlyReleaseIsNotReusedDuringNestedDelivery() {
		api.pingIsAsync = true;
		var outer = new java.util.concurrent.atomic.AtomicReference<Runnable>();
		var nested = new java.util.concurrent.atomic.AtomicReference<Runnable>();
		var listener = eventBus.register(PluginMessage.class, message -> {
			if (!message.getName().equals("result:ping"))
				return;
			@SuppressWarnings("unchecked")
			var retain = (java.util.function.Function<String, Runnable>) message.getData().get("retain");
			Runnable release = retain.apply("a");
			if ("outer".equals(message.getData().get("id"))) {
				outer.set(release);
				release.run();
				post(from("a"), "command:ping:inner");
				assertSame(release, retain.apply("a"));
			} else {
				nested.set(release);
				release.run();
			}
		}, 0);
		try {
			post(from("a"), "command:ping:outer");
			assertNotNull(outer.get());
			assertNotNull(nested.get());
			assertTrue(outer.get() != nested.get());
		} finally {
			eventBus.unregister(listener);
		}
	}

}
