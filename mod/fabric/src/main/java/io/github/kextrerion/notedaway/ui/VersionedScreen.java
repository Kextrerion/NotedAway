package io.github.kextrerion.notedaway.ui;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Bridges screen drawing for Minecraft 26.4, where the draw call gets the mouse position from the
 * graphics object. The NeoForge build has its own copy of this class for Minecraft 26.3.
 */
public abstract class VersionedScreen extends Screen {
	protected VersionedScreen(Component title) {
		super(title);
	}

	/** Draws the screen's own content. Call {@link #drawWidgets} to draw buttons and text boxes. */
	protected abstract void draw(GuiGraphicsExtractor g, int mouseX, int mouseY);

	@Override
	public final void extractRenderState(GuiGraphicsExtractor g) {
		draw(g, g.mouseX(), g.mouseY());
	}

	protected final void drawWidgets(GuiGraphicsExtractor g) {
		super.extractRenderState(g);
	}
}
