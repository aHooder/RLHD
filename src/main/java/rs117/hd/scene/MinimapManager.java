package rs117.hd.scene;

import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.api.Scene;
import net.runelite.api.Tile;
import net.runelite.api.WorldView;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import rs117.hd.HdPlugin;
import rs117.hd.api.HdApi;
import rs117.hd.api.HdSubscriptionChanged;
import rs117.hd.scene.materials.Material;
import rs117.hd.scene.tile_overrides.TileOverride;
import rs117.hd.scene.water_types.WaterType;
import rs117.hd.utils.ColorUtils;

import static rs117.hd.scene.tile_overrides.TileOverride.OVERLAY_FLAG;
import static rs117.hd.utils.HDUtils.HIDDEN_HSL;
import static rs117.hd.utils.MathUtils.clamp;

/** CPU approximation of terrain colors for minimap consumers, prepared only while subscribed. */
@Singleton
public class MinimapManager {
	@Inject
	private HdPlugin plugin;

	@Inject
	private HdApi api;

	@Inject
	private EventBus eventBus;

	@Inject
	private TileOverrideManager tileOverrides;

	@Inject
	private MaterialManager materials;

	@Inject
	private TextureManager textures;

	@Inject
	private ProceduralGenerator proceduralGenerator;

	private final AtomicInteger changes = new AtomicInteger();
	private final Map<Material, float[]> textureColors = new IdentityHashMap<>();
	private final Map<String, Object> payload = new HashMap<>();
	private final float[] lighting = new float[3];
	private SceneContext context;
	private int preparedChange;
	private long nextUpdate;
	private boolean updating;
	private int[] litColors;
	private int[][][][] paintColors;
	private int[][][][][] modelColors;
	private int[][][][] litPaintColors;
	private int[][][][][] litModelColors;

	public void startUp() {
		eventBus.register(this);
		changes.incrementAndGet();
	}

	public void shutDown() {
		eventBus.unregister(this);
		clear();
	}

	private void clear() {
		context = null;
		litColors = null;
		paintColors = litPaintColors = null;
		modelColors = litModelColors = null;
		textureColors.clear();
		payload.clear();
		nextUpdate = 0;
	}

	@Subscribe
	public void onHdSubscriptionChanged(HdSubscriptionChanged event) {
		if (event.event == HdApi.Event.minimap)
			changes.incrementAndGet();
	}

	public void invalidate(Scene scene) {
		// Invalidation can precede the scene becoming current. Rebuilding happens on the client thread.
		if (scene.getWorldViewId() == WorldView.TOPLEVEL && api.hasSubscriberFor(HdApi.Event.minimap))
			changes.incrementAndGet();
	}

	/** Called with resolved linear lighting before SkyRenderer normalizes it for the UBO. */
	public void update(float[] ambient, float[] directional) {
		if (updating)
			return;
		if (!api.hasSubscriberFor(HdApi.Event.minimap)) {
			if (context != null)
				clear();
			return;
		}
		SceneContext current = plugin.getSceneContext();
		if (current == null) {
			clear();
			return;
		}
		long now = System.nanoTime();
		boolean sceneChanged = current != context;
		if (!sceneChanged && now < nextUpdate)
			return;
		int change = changes.get();
		boolean rebuild = sceneChanged || change != preparedChange;
		boolean relight = rebuild;
		for (int i = 0; i < 3; i++) {
			// A minimap does not need sub-percent, per-frame lighting updates during the cycle.
			float value = Math.round((ambient[i] + directional[i]) * 100) / 100f;
			relight |= lighting[i] != value;
			lighting[i] = value;
		}
		if (!relight)
			return;
		updating = true;
		try {
			if (rebuild) {
				if (sceneChanged)
					textureColors.clear();
				prepareScene(current);
				context = current;
				preparedChange = change;
			}
			if (litColors == null)
				litColors = new int[65536];
			Arrays.fill(litColors, -1);
			for (int z = 0; z < paintColors.length; z++) {
				for (int x = 0; x < paintColors[z].length; x++) {
					for (int y = 0; y < paintColors[z][x].length; y++) {
						if (paintColors[z][x][y] != null)
							applyLighting(litPaintColors[z][x][y], paintColors[z][x][y], 4);
						if (modelColors[z][x][y] != null) {
							for (int face = 0; face < modelColors[z][x][y].length; face++)
								applyLighting(litModelColors[z][x][y][face], modelColors[z][x][y][face], 3);
						}
					}
				}
			}
			nextUpdate = now + 100_000_000;
			payload.put("scene", current.scene);
			payload.put("sceneOffset", current.sceneOffset);
			payload.put("paintColors", litPaintColors);
			payload.put("modelColors", litModelColors);
			api.sendEvent(HdApi.Event.minimap, payload);
		} finally {
			updating = false;
		}
	}

	private void prepareScene(SceneContext context) {
		Tile[][][] tiles = context.scene.getExtendedTiles();
		paintColors = new int[tiles.length][][][];
		modelColors = new int[tiles.length][][][][];
		litPaintColors = new int[tiles.length][][][];
		litModelColors = new int[tiles.length][][][][];
		for (int z = 0; z < tiles.length; z++) {
			paintColors[z] = new int[tiles[z].length][][];
			modelColors[z] = new int[tiles[z].length][][][];
			litPaintColors[z] = new int[tiles[z].length][][];
			litModelColors[z] = new int[tiles[z].length][][][];
			for (int x = 0; x < tiles[z].length; x++) {
				paintColors[z][x] = new int[tiles[z][x].length][];
				modelColors[z][x] = new int[tiles[z][x].length][][];
				litPaintColors[z][x] = new int[tiles[z][x].length][];
				litModelColors[z][x] = new int[tiles[z][x].length][][];
				for (int y = 0; y < tiles[z][x].length; y++) {
					Tile tile = tiles[z][x][y];
					if (tile == null)
						continue;
					var paint = tile.getSceneTilePaint();
					if (paint != null) {
						int[] colors = { paint.getSwColor(), paint.getSeColor(), paint.getNwColor(), paint.getNeColor(), 0, 0, 0, 0 };
						if (paint.getNwColor() == HIDDEN_HSL) {
							// Hidden surface tiles still have a vanilla minimap color.
							Arrays.fill(colors, ColorUtils.srgbToPackedHsl(ColorUtils.srgb(paint.getRBG())));
						} else {
							colorTile(colors, 4, paint.getTexture(), tileOverrides.getOverride(context, tile));
						}
						paintColors[z][x][y] = colors;
						litPaintColors[z][x][y] = new int[8];
					}
					var model = tile.getSceneTileModel();
					if (model == null)
						continue;
					int faces = model.getFaceX().length;
					modelColors[z][x][y] = new int[faces][6];
					litModelColors[z][x][y] = new int[faces][6];
					int level = tile.getRenderLevel();
					var location = tile.getSceneLocation();
					int tx = location.getX() + context.sceneOffset;
					int ty = location.getY() + context.sceneOffset;
					int[] world = context.sceneToWorld(location.getX(), location.getY(), level);
					int overlay = OVERLAY_FLAG | context.scene.getOverlayIds()[level][tx][ty];
					int underlay = context.scene.getUnderlayIds()[level][tx][ty];
					for (int face = 0; face < faces; face++) {
						int[] colors = modelColors[z][x][y][face];
						colors[0] = model.getTriangleColorA()[face];
						colors[1] = model.getTriangleColorB()[face];
						colors[2] = model.getTriangleColorC()[face];
						if (colors[0] == HIDDEN_HSL) {
							Arrays.fill(colors, HIDDEN_HSL);
							continue;
						}
						int texture = model.getTriangleTextureId() == null ? -1 : model.getTriangleTextureId()[face];
						var override = tileOverrides.getOverride(context, tile, world,
							ProceduralGenerator.isOverlayFace(tile, face) ? overlay : underlay);
						colorTile(colors, 3, texture, override);
					}
				}
			}
		}
	}

	private void colorTile(int[] colors, int corners, int texture, TileOverride override) {
		WaterType water = proceduralGenerator.seasonalWaterType(override, texture);
		if (water != WaterType.NONE) {
			Arrays.fill(colors, ColorUtils.srgbToPackedHsl(ColorUtils.linearToSrgb(water.getSurfaceColor())));
			return;
		}
		Material material = texture == -1 ? Material.NONE : materials.fromVanillaTexture(texture);
		if (material.isFallbackVanillaMaterial)
			override = TileOverride.NONE;
		float[] tint = averageColor(material);
		for (int i = 0; i < corners; i++) {
			colors[i] = override.modifyColor(colors[i]);
			float[] rgb = ColorUtils.srgbToLinear(ColorUtils.packedHslToSrgb(colors[i]));
			for (int c = 0; c < 3; c++)
				rgb[c] *= tint[c];
			colors[corners + i] = ColorUtils.srgbToPackedHsl(ColorUtils.linearToSrgb(rgb));
		}
	}

	private float[] averageColor(Material material) {
		material = material.resolveTextureOwner();
		float[] color = textureColors.get(material);
		if (color != null)
			return color;
		color = new float[] { 1, 1, 1 };
		if (material != Material.NONE) {
			var image = textures.loadTexture(material.getTextureName(), material.vanillaTextureIndex);
			if (image != null) {
				double r = 0, g = 0, b = 0, weight = 0;
				for (int y = 0; y < image.getHeight(); y++) {
					for (int x = 0; x < image.getWidth(); x++) {
						int pixel = image.getRGB(x, y);
						float alpha = (pixel >>> 24) / 255f;
						r += ColorUtils.srgbToLinear((pixel >> 16 & 255) / 255f) * alpha;
						g += ColorUtils.srgbToLinear((pixel >> 8 & 255) / 255f) * alpha;
						b += ColorUtils.srgbToLinear((pixel & 255) / 255f) * alpha;
						weight += alpha;
					}
				}
				if (weight > 0) {
					color[0] = (float) (r / weight);
					color[1] = (float) (g / weight);
					color[2] = (float) (b / weight);
				}
			}
		}
		textureColors.put(material, color);
		return color;
	}

	private void applyLighting(int[] out, int[] colors, int corners) {
		for (int i = 0; i < colors.length; i++) {
			if (colors[i] == HIDDEN_HSL) {
				out[i] = HIDDEN_HSL;
				continue;
			}
			int hsl = colors[i] & 0xFFFF;
			if (litColors[hsl] == -1) {
				float[] rgb = ColorUtils.srgbToLinear(ColorUtils.packedHslToSrgb(hsl));
				for (int c = 0; c < 3; c++)
					rgb[c] = clamp(rgb[c] * lighting[c], 0, 1);
				litColors[hsl] = ColorUtils.srgbToPackedHsl(ColorUtils.linearToSrgb(rgb));
			}
			out[i] = litColors[hsl];
			// Preserve the old minimap convention: one hue/saturation per triangle or paint.
			if (i % corners != 0)
				out[i] = out[i / corners * corners] & 0xFF80 | out[i] & 0x7F;
		}
	}
}
