package io.github.kextrerion.notedaway.ui;

import io.github.kextrerion.notedaway.Config;
import io.github.kextrerion.notedaway.Store;
import io.github.kextrerion.notedaway.data.Item;
import io.github.kextrerion.notedaway.data.Plan;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;

import java.util.ArrayList;
import java.util.List;

/** Shows the pinned plan's open steps in a corner of the screen while you play. */
public final class PlanHud implements HudElement {
	private static final int MAX_WIDTH = 170;
	private static final int PAD = 4;
	private static final int LINE = 11;

	private final Config config;
	private final Store store;

	public PlanHud(Config config, Store store) {
		this.config = config;
		this.store = store;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor g) {
		Minecraft mc = Minecraft.getInstance();
		if (!config.hudEnabled || !store.isLinked() || mc.player == null) return;
		if (mc.gui.hud.isHidden() || mc.gui.hud.getDebugOverlay().showDebugScreen()) return;
		if (mc.gui.screen() instanceof PlansScreen) return;
		Plan plan = store.hudPlan();
		if (plan == null) return;

		Font font = mc.font;
		List<Item> open = new ArrayList<>();
		for (Item item : plan.itemsForDisplay()) {
			if (!item.done) open.add(item);
		}
		int done = plan.doneCount();
		int total = plan.items.size();

		String count = total == 0 ? "" : " " + done + "/" + total;
		int countWidth = font.width(count);
		String title = Ui.ellipsize(font, plan.title, MAX_WIDTH - countWidth);
		int shown = Math.min(open.size(), config.hudMaxItems);
		List<String> lines = new ArrayList<>();
		for (int i = 0; i < shown; i++) lines.add(Ui.ellipsize(font, open.get(i).text, MAX_WIDTH - Ui.BOX - 4));
		String footer = null;
		if (open.size() > shown) footer = "+" + (open.size() - shown) + " more";
		else if (total > 0 && open.isEmpty()) footer = "All done!";

		int width = font.width(title) + countWidth;
		for (String line : lines) width = Math.max(width, Ui.BOX + 4 + font.width(line));
		if (footer != null) width = Math.max(width, font.width(footer));
		width += PAD * 2;
		int height = PAD * 2 + LINE * (1 + lines.size() + (footer != null ? 1 : 0)) - 2;

		int x = config.hudCorner == Config.HudCorner.TOP_RIGHT ? g.guiWidth() - width - 4 : 4;
		int y = 4;
		g.fill(x, y, x + width, y + height, 0x90000000);
		g.fill(x, y, x + 2, y + height, Ui.GREEN);

		int tx = x + PAD + 1;
		int ty = y + PAD;
		g.text(font, title, tx, ty, Ui.WHITE, true);
		g.text(font, count, tx + font.width(title), ty, Ui.GRAY, true);
		ty += LINE;
		for (String line : lines) {
			Ui.checkbox(g, tx, ty - 1, false);
			g.text(font, line, tx + Ui.BOX + 4, ty, Ui.LIGHT, true);
			ty += LINE;
		}
		if (footer != null) g.text(font, footer, tx, ty, open.isEmpty() ? Ui.GREEN : Ui.GRAY, true);
	}
}
