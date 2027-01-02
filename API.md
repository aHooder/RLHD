# 117 HD plugin API — v1 (work in progress)

The transport uses RuneLite's `PluginMessage`, with namespace `117hd:v1` and fixed
names such as `command:ping`, `result:ping`, `error:protocol`, and `event:startup`.
This is a trusted, in-process API. Sender IDs are routing labels, not authenticated
identities. Commands and their implementation remain experimental.

## Envelope

| Field | Meaning |
| --- | --- |
| `sender` | Nonempty plugin ID other than `*`. HD uses `117hd`. |
| `target` | Recipient ID, or `*` for broadcast. Omitted means HD. |
| `id` | Optional nonempty String, Integer, or Long; mandatory for async commands. Replies echo it. |
| `data` | Optional `Map<String, Object>` containing arguments or results. |
| `ownership` | Contract when a recipient needs to retain this envelope’s `data`: `copy` (default), `transfer`, or `borrow`. |
| `retain` | Required with `borrow`: `Function<String, Runnable>` acquiring a lease for the given peer ID and returning its release callback. |

```java
eventBus.post(new PluginMessage("117hd:v1", "command:ping",
    Map.of("sender", "my-plugin", "id", 1L)));
// result:ping: {sender: "117hd", target: "my-plugin", id: 1L, data: {}}
```

Envelopes are borrowed until the receiving callback returns. HD reuses outgoing
messages and exposes their envelopes through read-only maps. Never retain the
envelope: copy the fields you need. Do not mutate received data. Ignore unknown
response/envelope fields so compatible additions do not break consumers.

IDs correlate requests; they do not deduplicate execution. Keep IDs unique across
restarts while old replies could arrive, clear pending requests on shutdown, and
ignore unmatched replies. Broadcast commands may receive several replies.

Errors are returned even for broadcast commands. The name identifies the category
(`error:protocol`, `error:exception`, or `error:busy`), and data contains `request`
(the originating name) and `message` (printable text). Results and errors are
terminal and never generate another protocol error.

## Commands and replies

Java command declarations use `ASYNC`, `VOID`, `CLIENT_THREAD`, and `RETAIN_INPUTS` flags, resolved
to final booleans once in the constructor. The no-argument constructor selects a
synchronous command which returns a result. `VOID` suppresses synchronous success
replies. `ASYNC` always produces a completion reply while the session remains active,
even when combined with `VOID`. All commands report errors.
`CLIENT_THREAD` applies only to synchronous receipt: wrong-thread calls produce
an error, assert when assertions are enabled, and never execute the command.
Async implementations own their scheduling; the transport does not block on or
implicitly dispatch them to the client thread.

| Command | Execution | Successful result |
| --- | --- | --- |
| `ping` | Synchronous, any thread | Empty map |
| `pingAsync` | RuneLite executor | Echo of the input data map |
| `capabilities` | Synchronous, any thread | Commands, execution/reply flags, events and async limits |
| `setObjectId` | Synchronous, client thread | None |
| `setUnlit` | Synchronous, client thread | None |
| `setFog` | Synchronous, any thread | None |
| `setLight` | Synchronous, any thread | None |
| `setResourcePacks` | Synchronous, client thread | None (reload queued) |

`setObjectId` takes `models: Model[]`, `objectId: Integer`, and optional
`uvModel: Model` (a matching model at rest). `objectId: -1` clears the sender's
assignments. `setUnlit` takes `models` and `unlit: Boolean`; false clears that
sender's unlit assignment. These two kinds of assignment replace one another.

`setFog` takes `depth: Number` (environment fog units; -1 clears), plus optional:

- `color: java.awt.Color`: daytime fog tint.
- `nightColor: java.awt.Color`: the tint at night with the cycle enabled; defaults
  to the area's night sky. It accompanies `color` and has no effect without it.
- `groundFog: Number` in [0, 1]: minimum ground fog opacity, default 0.
- `skyCover: Number` in [0, 1]: sky coverage with the cycle enabled, default 0.
  This hides stars and celestial bodies even outside Dynamic fog mode.
- `fade: Number` in [0, 60] seconds: transition duration. Omitted or -1 uses the
  usual environment transition length.

Fog depth, tint and ground fog apply only in Dynamic fog mode. The deepest
contribution wins; both colors come from the deepest contribution with a daytime
color. Maximum ground fog and sky cover are selected independently. Clearing a
sender's fog also clears its sky cover.

`setLight` takes optional `directional` and `ambient` multipliers in [0, 1], each
defaulting to 1, and the same optional `fade`. Both multipliers at 1 clear the
sender's contribution. The darkest contribution wins. It applies after night
adaptation, with or without the cycle enabled.

### Resource packs

`setResourcePacks` replaces only the sender's previous pack settings. It accepts:

- `overlay: String`: an existing directory inside `RuneLite.RUNELITE_DIR`.
  Omitted or empty removes that sender's directory.
- `disabledMaterials: List<String>`: texture names without extensions, compared
  case-insensitively. These skip replacement textures, allowing vanilla fallback
  where available. The list is copied; omitted means empty.
- `tzhaarReskin: Boolean`: enables the TzHaar reskin in addition to the user's
  setting. Omitted means false.

An empty data map clears that sender's settings. Other senders retain theirs.
Texture exclusions are combined, and any sender can enable the TzHaar reskin.
For files, the most recently submitted overlay has priority. Canonical file paths
must remain inside the pack directory, including symlink targets.

The directory may contain `materials.json`, `water_types.json`,
`tile_overrides.json`, `model_overrides.json`, `sky_presets.json`,
`environments.json`, and `lights.json`. Each supplied JSON file replaces the
**whole file**: peers must merge definitions beforehand, retaining required
built-in definitions. Missing files fall back to earlier peers, then the normal
asset paths. Textures live under `materials/<texture-name>.png` or `.jpg`.
Unreadable or unparseable files fall back with a warning; this is not transactional
validation of all cross-file references or normalization rules.

Acceptance queues a reload through the usual config-processing path. It does not
mean GPU uploads or scene rebuilding have completed. Multiple submissions before
processing coalesce; freeze frame defers processing. Reloading can be expensive,
so this command is not suitable for per-frame use. Pack files are neither written
nor watched: resubmit after modifying them, even if the path is unchanged.
All peer pack settings are cleared when the API shuts down.

### Reply policy alternatives

Current behavior preserves cheap fire-and-forget synchronous mutations while
queries return data. Other possible policies are always acknowledging success
(simple, but adds a post per mutation), or adding an explicit request-side `reply`
flag (caller chooses acknowledgments, with more protocol state). Using presence
of `id` for acknowledgments would conflate correlation of errors with requesting
success replies. No policy change is made yet.

## Events and subscriptions

`subscribe:<event>` and `unsubscribe:<event>` are idempotent. Subscriptions signal
demand, not exclusive delivery: an event is broadcast once when anyone wants it.
Recipients must filter the namespace, sender, target and name. Startup and shutdown
are unconditional broadcasts. Incoming events remain their original PluginMessage;
HD does not allocate and post a second wrapper event.

Internal `HdSubscriptionChanged` notifications are synchronous, reusable objects
with a shared concurrent subscriber set. Internal consumers must not modify it.
This is a **current-state invalidation**, not an ordered change log. Nested or
concurrent subscription changes can update the set during a callback; read the
current state when doing the work, and do not assume iteration is a snapshot.
No API lock is held while notifying listeners.

## Ownership and async cleanup

The contract describes the **incoming data**, whether this is a command or a
result. It does not request a particular ownership mode for the eventual reply.
By default every command receives the original data for read-only access during
its initial execution, including async commands. No copy or retention callback is
needed, and ownership fields are not inspected on this path.

An async command marked `RETAIN_INPUTS` needs access after `executeAsync` returns
its future. Only then does HD apply the following ownership contract before calling
it. Without that flag, the implementation must finish reading inputs before
returning its future; background work must use independently owned values prepared
during the initial call. Returning a result which aliases inputs also requires the
flag. `pingAsync` has it because it echoes the input later. Capability discovery
exposes this as `retainsInputs`.

To keep data beyond delivery:

- `copy` (default): the recipient must copy it before returning. HD copies async
  input maps, lists and arrays recursively, preserving shared references and cycles.
  Strings, boxed primitives and `Color` are immutable and shared. Unsupported
  objects fail with a protocol error rather than silently sharing mutable state.
- `transfer`: the recipient can use the data directly. The sender relinquishes
  the entire data graph, including its outer map, and must not mutate or reuse it.
  This requires a single target; broadcasts and multiple-peer targets must never
  transfer ownership. HD accepts transfer only with an omitted target or `117hd`. This is not an acceptance
  acknowledgement: a stopped or rejecting recipient may simply discard the data.
  Native resources still require a command-specific disposal contract.
- `borrow`: the recipient calls `retain.apply(itsPeerId)` during delivery, before
  scheduling work, and later invokes the returned `Runnable` after its last access.
  The sender keeps the entire data graph stable until all borrowers release it.
  No copy is made, including of the outer map.

The same borrow callback shape is used in both directions. For a request, the peer
provides it and HD acquires using `117hd`. For an async result, HD provides it and
the receiving peer acquires using its own ID. There is no separate `release` field.
Retain must either succeed and return a non-null release callback, or throw without
acquiring ownership. Callbacks must be thread-safe, nonblocking, and safe after
plugin shutdown. The sender keeps its own reference until `post` returns, so each
accepting broadcast recipient can acquire its own lease; a stopped recipient acquires none.

The existing synchronous model commands have separate resource registration
semantics. Adding generic retained inputs to a synchronous command needs an explicit
lifetime endpoint; `RETAIN_INPUTS` currently requires async completion so cleanup
has a defined owner.

Internal async implementations return `AsyncResult(data, cleanup)`. Cleanup runs
automatically after dispatch, or without dispatch when a result is stale. If a
recipient needs the result longer:

```java
@SuppressWarnings("unchecked")
var retain = (java.util.function.Function<String, Runnable>) message.getData().get("retain");
Runnable release = retain.apply("my-plugin"); // Call during delivery.
// Keep the data, not the envelope. Later, after the final access:
release.run();
```

Each result allows one lease per peer ID. Repeated retain calls for that peer
return the same release callback. After release, discard the callback: it may be reused
for a newer result belonging to the **same peer ID**. Calling an old callback again
may therefore release that peer's newer lease. It can never release another peer's
lease. Multiple outstanding results for one peer have distinct callbacks. A peer must coordinate its own consumers before
releasing. Call retain synchronously on the delivery thread. The retain function is itself
borrowed and reused with the outgoing message: do not save or invoke it later. These IDs are still trusted labels, not authentication.

An echoed input stays retained until all result leases are released. Cleanup runs
outside locks, on whichever thread performs the final release. Do not retain raw
GPU handles that renderer teardown will invalidate. A scene change may logically
invalidate a result, but must not recycle memory while a peer could be reading it.

There are currently limits of 64 outstanding async requests per sender and 256
total, including retained results and previous sessions. `capabilities` reports
these limits. Saturation returns `error:busy` before retaining inputs. These are
count limits, not memory-size limits; each large-data command needs an allocation
limit too. The transport does not blindly cancel futures: cancellation does not
prove a worker stopped reading its inputs. Complete the future only after all
worker access has stopped. Long-lived scene/frame resources need their own contract.

## Lifecycle and reentrancy

Nested calls are supported. Never wait for callbacks while holding a lock another
caller needs. There is no global ordering between posting threads. Synchronous
commands complete on the posting thread; async completion may even happen before
`post` returns. Completion means the command's documented effect was applied, not
that a frame displaying it was rendered.

Shutdown stops admission, drains admitted calls, clears API state, then broadcasts
shutdown. Renderer teardown waits for this without blocking the client thread.
Restart waits for teardown. Async computations are not included in that drain:
they must not access live renderer resources in the background. Async commands
are responsible for safe scheduling and resource lifetimes; their completions
must not mutate a subsequent session. Stale results are cleaned up without reply.

Subscriptions and resource handles are session-scoped. Recreate them on startup.
Requests posted after restart belong to the new session even if prepared earlier;
callers should discard queued old requests where that would be inappropriate.

## Implementation and pooling

Outgoing messages use bounded thread-local pools per fixed message name. Nested
dispatch borrows a different envelope. That envelope also provides the retain
dispatcher; no result lease, peer map, or release callback is created unless a peer
requests retention. Async execution with retained inputs and default ownership allocates its input copy,
future/completion machinery and result as appropriate.

Release callbacks are pooled separately by peer ID, never reassigned to another
peer. A callback is reusable only after it has been released and its original
delivery has finished. Idle storage is bounded to four callbacks per cached peer,
with at most 64 cached peer IDs. Outstanding callbacks remain valid across shutdown
until released. Result lease state is not pooled.

The existing ConcurrentPool adds shared locking and renderer-shutdown coupling;
it offers no clear advantage over these bounded pools. Expensive payload buffers
may merit pooling within the command that owns them.

## Minimap terrain colors

Subscribe with `subscribe:minimap` and remove demand with `unsubscribe:minimap`.
HD broadcasts `event:minimap` once for all subscribers on the client thread after
lighting is resolved. It describes the current top-level scene for either renderer;
child worldviews and minimap object icons are not included.

The payload contains:

- `scene`: the RuneLite `Scene` identifying the snapshot; a borrowed engine reference,
  not something to deep-copy or access from a worker.
- `sceneOffset`: add this to ordinary scene tile coordinates to index the arrays.
- `paintColors: int[][][][]`: `[plane][extendedX][extendedY][8]`, with SW, SE, NW,
  NE packed-HSL colors followed by the four texture-tinted equivalents.
- `modelColors: int[][][][][]`: `[plane][extendedX][extendedY][face][6]`, with A, B,
  C packed-HSL colors followed by their texture-tinted equivalents.

Missing paints/models have null tile entries. Model arrays have the actual face
count, rather than the old branch's fixed six-face allocation. Hidden model faces
retain `HIDDEN_HSL` (12345678). Hidden paints use their vanilla minimap RGB color.
Colors approximate tile overrides, water surface colors, texture averages and
ambient plus directional lighting; they do not reproduce shadows, reflections,
normal maps or ground blending. Lighting is clamped for the packed-HSL output.

The envelope uses `ownership: "copy"`. Arrays are read-only during delivery and may
be overwritten on a subsequent update. Copy the arrays you need before returning;
never retain the envelope or mutate its arrays. This event does not offer a lease.
Updates are coalesced to at most 10 Hz within a scene, with lighting rounded to 0.01
per linear RGB channel. A new scene is published immediately on its next rendered
frame. Subscription changes and top-level zone invalidations rebuild the snapshot.
No terrain processing occurs without subscribers, and cached data is cleared on
the next frame after the final unsubscribe or when HD shuts down.
