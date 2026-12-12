package io.github.kextrerion.notedaway.ui;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.input.MouseButtonEvent;

/** Shared colours and small drawing helpers. Colours are ARGB. */
final class Ui {
	static final int WHITE = 0xFFFFFFFF;
	static final int LIGHT = 0xFFE0E0E0;
	static final int GRAY = 0xFFA0A0A0;
	static final int DARK_GRAY = 0xFF6A6A6A;
	static final int GREEN = 0xFF7CD650;
	static final int RED = 0xFFFF6B5B;
	static final int YELLOW = 0xFFF3D48B;
	static final int PANEL = 0x80000000;
	static final int HOVER = 0x28FFFFFF;
	static final int SELECTED = 0x48FFFFFF;
	static final int BOX = 8;

	private Ui() {
	}

	// Written with button() rather than isLeftMouse(), which Minecraft 26.3 does not have.
	static boolean isLeft(MouseButtonEvent event) {
		return event.button() == InputConstants.MOUSE_BUTTON_LEFT;
	}

	static boolean isRight(MouseButtonEvent event) {
		return event.button() == InputConstants.MOUSE_BUTTON_RIGHT;
	}

	/** Cuts text to fit maxWidth, ending in "...". */
	static String ellipsize(Font font, String text, int maxWidth) {
		if (font.width(text) <= maxWidth) return text;
		String dots = "...";
		return font.plainSubstrByWidth(text, Math.max(0, maxWidth - font.width(dots))) + dots;
	}

	/** A small checkbox, drawn with plain rectangles so it looks the same everywhere. */
	static void checkbox(GuiGraphicsExtractor g, int x, int y, boolean checked) {
		g.outline(x, y, BOX, BOX, checked ? GREEN : GRAY);
		if (checked) g.fill(x + 2, y + 2, x + BOX - 2, y + BOX - 2, GREEN);
	}

	static boolean inside(double mx, double my, int x, int y, int w, int h) {
		return mx >= x && mx < x + w && my >= y && my < y + h;
	}
}
