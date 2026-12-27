package rs117.hd.overlays;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import javax.inject.Inject;
import javax.inject.Singleton;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.ui.overlay.OverlayPosition;

@Singleton
public class StartupOverlay extends Overlay {
	private static final String MESSAGE = "Loading 117 HD - please wait";

	@Inject
	private OverlayManager overlayManager;

	private volatile int progress;
	private volatile String message = MESSAGE;
	private boolean optimizing;

	public StartupOverlay() {
		setPosition(OverlayPosition.TOP_LEFT);
		setLayer(OverlayLayer.ABOVE_WIDGETS);
	}

	public void show() {
		message = MESSAGE;
		optimizing = false;
		progress = 0;
		overlayManager.add(this);
	}

	public void setProgress(int percent) {
		progress = Math.max(progress, Math.min(100, percent));
	}

	public void updateOptimizationProgress(int pending, int total) {
		if (pending == 0) {
			if (optimizing)
				hide();
		} else {
			message = "Optimizing shaders - please wait";
			progress = 100 * (total - pending) / total;
			if (!optimizing) {
				optimizing = true;
				overlayManager.add(this);
			}
		}
	}

	public void hide() {
		optimizing = false;
		overlayManager.remove(this);
	}

	@Override
	public Dimension render(Graphics2D graphics) {
		graphics.setFont(FontManager.getRunescapeFont());
		var metrics = graphics.getFontMetrics();
		int width = metrics.stringWidth(message) + 12;
		int height = metrics.getHeight() * 2 + 8;
		graphics.setColor(Color.BLACK);
		graphics.fillRect(0, 0, width, height);
		graphics.setColor(Color.WHITE);
		graphics.drawRect(0, 0, width - 1, height - 1);
		graphics.drawString(message, 6, 4 + metrics.getAscent());
		String percent = "(" + progress + "%)";
		graphics.drawString(
			percent, (width - metrics.stringWidth(percent)) / 2,
			4 + metrics.getHeight() + metrics.getAscent()
		);
		return new Dimension(width, height);
	}
}
