package rs117.hd.scene;

import com.google.gson.Gson;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.annotation.Nullable;
import javax.inject.Singleton;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.RuneLite;
import rs117.hd.utils.ResourcePath;

/** Peer-owned, pre-merged asset folders. No downloading or modification of pack files. */
@Slf4j
@Singleton
public class PluginResourcePackRegistry {
	public static final String RELOAD_KEY = "apiResourcePacks";

	/** Internal notification; HdPlugin coalesces reloads with pending configuration changes. */
	public static final class PluginResourcePacksChanged {}

	@RequiredArgsConstructor
	private static final class Overlay {
		@Nullable
		final File directory;
		final Set<String> disabledMaterials;
		final boolean tzhaarReskin;
	}

	private final Map<String, Overlay> overlays = new LinkedHashMap<>();
	private volatile Overlay[] current = new Overlay[0];

	/** Same-path submissions deliberately reload: peers may have rebuilt the files in place. */
	public synchronized boolean setOverlay(String sender, @Nullable String path, boolean tzhaarReskin, Set<String> disabledMaterials) {
		File directory = null;
		if (path != null && !path.isEmpty()) {
			try {
				directory = new File(path).getCanonicalFile();
				if (!directory.isDirectory() || !directory.toPath().startsWith(RuneLite.RUNELITE_DIR.getCanonicalFile().toPath()))
					throw new IllegalArgumentException("overlay must be an existing directory inside " + RuneLite.RUNELITE_DIR);
			} catch (IOException ex) {
				throw new IllegalArgumentException("Cannot resolve overlay directory", ex);
			}
		}
		Overlay next = new Overlay(directory, Set.copyOf(disabledMaterials), tzhaarReskin);
		if (directory == null && disabledMaterials.isEmpty() && !tzhaarReskin) {
			if (overlays.remove(sender) == null)
				return false;
		} else {
			overlays.remove(sender);
			overlays.put(sender, next);
		}
		current = overlays.values().toArray(new Overlay[0]);
		return true;
	}

	public synchronized void clear() {
		overlays.clear();
		current = new Overlay[0];
	}

	/** Resolves each file independently, newest peer first, falling back on invalid JSON. */
	public <T> T loadJson(Gson gson, String filename, ResourcePath fallback, Class<T> type) throws IOException {
		Overlay[] snapshot = current;
		for (int i = snapshot.length - 1; i >= 0; i--) {
			ResourcePath file = file(snapshot[i], filename);
			if (file == null)
				continue;
			try {
				T result = file.loadJson(gson, type);
				if (result == null || filename.equals("environments.json") &&
					result instanceof Object[] && ((Object[]) result).length == 0)
					throw new IOException("Empty asset definition");
				return result;
			} catch (Exception ex) {
				log.warn("Ignoring invalid resource pack file {}", file, ex);
			}
		}
		return fallback.loadJson(gson, type);
	}

	public boolean isMaterialDisabled(String filename) {
		String name = filename.toLowerCase(Locale.ROOT);
		for (Overlay overlay : current)
			if (overlay.disabledMaterials.contains(name))
				return true;
		return false;
	}

	public boolean isTzhaarReskin() {
		for (Overlay overlay : current)
			if (overlay.tzhaarReskin)
				return true;
		return false;
	}

	/** Rare texture-loading path; candidates allow a broken upper layer to fall back to lower peers. */
	public List<ResourcePath> textures(String filename, String[] extensions) {
		List<ResourcePath> files = new ArrayList<>();
		Overlay[] snapshot = current;
		for (int i = snapshot.length - 1; i >= 0; i--) {
			for (String extension : extensions) {
				ResourcePath file = file(snapshot[i], "materials/" + filename + "." + extension);
				if (file != null)
					files.add(file);
			}
		}
		return files;
	}

	@Nullable
	private static ResourcePath file(Overlay overlay, String relative) {
		if (overlay.directory == null)
			return null;
		try {
			File file = new File(overlay.directory, relative).getCanonicalFile();
			// Check each resolved file too: a texture name or symlink must not escape the pack.
			if (file.toPath().startsWith(overlay.directory.toPath()) && file.isFile())
				return ResourcePath.path(file);
		} catch (IOException ex) {
			log.debug("Cannot resolve resource pack file {}", relative, ex);
		}
		return null;
	}
}
