package io.github.kextrerion.notedaway.ui;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Bridges screen drawing for Minecraft 26.3, where the draw call is handed the mouse position.
 * The Fabric build has its own copy of this class for Minecraft 26.4.
 */
public abstract class VersionedScreen extends Screen {
	private int mouseX;
	private int mouseY;
	private float partialTick;

	protected VersionedScreen(Component title) {
		super(title);
	}

	/** Draws the screen's own content. Call {@link #drawWidgets} to draw buttons and text boxes. */
	protected abstract void draw(GuiGraphicsExtractor g, int mouseX, int mouseY);

	@Override
	public final void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
		this.mouseX = mouseX;
		this.mouseY = mouseY;
		this.partialTick = partialTick;
		draw(g, mouseX, mouseY);
	}

	protected final void drawWidgets(GuiGraphicsExtractor g) {
		super.extractRenderState(g, mouseX, mouseY, partialTick);
	}
}
