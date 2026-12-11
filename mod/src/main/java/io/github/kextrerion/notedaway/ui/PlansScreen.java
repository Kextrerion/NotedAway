package io.github.kextrerion.notedaway.ui;

import io.github.kextrerion.notedaway.Config;
import io.github.kextrerion.notedaway.Store;
import io.github.kextrerion.notedaway.data.Item;
import io.github.kextrerion.notedaway.data.Plan;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.util.FormattedCharSequence;

import java.net.URI;
import java.util.List;
import java.util.Objects;

/**
 * The plans screen (press N). Three views: linking the game, your plans, and settings.
 * Lists are drawn by hand so they look the same across Minecraft versions.
 */
public final class PlansScreen extends Screen {
	private enum View { LINK, PLANS, SETTINGS }

	private static final int ROW = 14;
	private static final int MARGIN = 8;
	private static final int TOP = 32;

	private final Config config;
	private final Store store;
	private View view;

	// Plans view state
	private String selectedPlanId;
	private String editingItemId;
	private double planScroll;
	private double itemScroll;
	private long deleteArmedUntil;
	private long unlinkArmedUntil;

	// Widgets of the current view (null when not shown)
	private EditBox newPlanBox;
	private EditBox itemBox;
	private EditBox serverBox;
	private Button addItemButton;
	private Button deletePlanButton;
	private Button pinButton;
	private Button unlinkButton;

	// Text typed into boxes survives a window resize or view change
	private String newPlanDraft = "";
	private String itemDraft = "";
	private String serverDraft;

	// What the widgets were built for, to rebuild when it changes
	private boolean builtLinked;
	private String builtLinkCode;

	public PlansScreen(Config config, Store store) {
		super(Component.literal("NotedAway"));
		this.config = config;
		this.store = store;
		this.selectedPlanId = config.selectedPlanId;
		this.view = store.isLinked() ? View.PLANS : View.LINK;
		store.onScreenOpened();
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}

	// ------------------------------------------------------------------------------------------
	// Layout
	// ------------------------------------------------------------------------------------------

	private int contentBottom() {
		return height - 32;
	}

	private int leftWidth() {
		return Math.clamp(width * 3 / 10, 100, 160);
	}

	private int rightX() {
		return MARGIN + leftWidth() + 10;
	}

	private int rightWidth() {
		return width - rightX() - MARGIN;
	}

	private int planListTop() {
		return TOP;
	}

	private int planListBottom() {
		return contentBottom() - 24;
	}

	private int itemsTop() {
		Plan plan = selectedPlan();
		int y = TOP + 24 + 11;
		if (plan != null && !plan.note.isBlank()) y += noteLines(plan).size() * 10 + 2;
		return y;
	}

	private int itemsBottom() {
		return contentBottom() - 24;
	}

	private List<FormattedCharSequence> noteLines(Plan plan) {
		List<FormattedCharSequence> lines = font.split(FormattedText.of(plan.note), rightWidth());
		return lines.size() > 3 ? lines.subList(0, 3) : lines;
	}

	@Override
	protected void init() {
		if (!store.isLinked()) view = View.LINK;
		else if (view == View.LINK) view = View.PLANS;
		builtLinked = store.isLinked();
		builtLinkCode = store.linkCode();
		newPlanBox = itemBox = serverBox = null;
		addItemButton = deletePlanButton = pinButton = unlinkButton = null;

		switch (view) {
			case LINK -> initLink();
			case PLANS -> initPlans();
			case SETTINGS -> initSettings();
		}
	}

	private void initLink() {
		int pw = Math.min(300, width - 20);
		int px = (width - pw) / 2;
		int y = TOP + 34;
		if (store.linkCode() == null) {
			serverBox = new EditBox(font, px, y + 10, pw, 20, Component.literal("Server"));
			serverBox.setMaxLength(200);
			serverBox.setValue(serverDraft != null ? serverDraft : config.server);
			serverBox.setHint(Component.literal("https://notedaway.example.workers.dev").withStyle(ChatFormatting.DARK_GRAY));
			serverBox.setResponder(v -> serverDraft = v);
			addRenderableWidget(serverBox);
			addRenderableWidget(Button.builder(Component.literal(store.isLinkRequested() ? "Asking..." : "Get a link code"), b -> {
				store.setServer(serverBox.getValue());
				serverDraft = null;
				store.startLink();
				rebuildWidgets();
			}).bounds(px, y + 36, pw, 20).build());
		} else {
			int bw = (pw - 8) / 3;
			int by = TOP + 112;
			addRenderableWidget(Button.builder(Component.literal("Open link"), b -> {
				ConfirmLinkScreen.confirmLinkNow(this, URI.create(store.linkUrl()));
			}).bounds(px, by, bw, 20).tooltip(Tooltip.create(Component.literal("Opens the link in your browser on this computer"))).build());
			addRenderableWidget(Button.builder(Component.literal("Copy link"), b -> {
				Minecraft.getInstance().keyboardHandler.setClipboard(store.linkUrl());
				b.setMessage(Component.literal("Copied!"));
			}).bounds(px + bw + 4, by, bw, 20).build());
			addRenderableWidget(Button.builder(Component.literal("Cancel"), b -> {
				store.cancelLink();
				rebuildWidgets();
			}).bounds(px + 2 * (bw + 4), by, bw, 20).build());
		}
		addFooter(List.of(Button.builder(Component.literal("Done"), b -> onClose()).build()));
	}

	private void initPlans() {
		int lw = leftWidth();
		int cb = contentBottom();

		newPlanBox = new EditBox(font, MARGIN, cb - 20, lw - 22, 20, Component.literal("New plan"));
		newPlanBox.setMaxLength(100);
		newPlanBox.setHint(Component.literal("New plan...").withStyle(ChatFormatting.DARK_GRAY));
		newPlanBox.setValue(newPlanDraft);
		newPlanBox.setResponder(v -> newPlanDraft = v);
		addRenderableWidget(newPlanBox);
		addRenderableWidget(Button.builder(Component.literal("+"), b -> createPlan())
			.bounds(MARGIN + lw - 20, cb - 20, 20, 20)
			.tooltip(Tooltip.create(Component.literal("Create plan")))
			.build());

		Plan plan = selectedPlan();
		if (plan != null) {
			int rx = rightX();
			int rw = rightWidth();
			String deleteLabel = "Delete plan";
			int dw = font.width(deleteLabel) + 12;
			deletePlanButton = addRenderableWidget(Button.builder(Component.literal(deleteLabel), b -> deletePlan())
				.bounds(rx + rw - dw, TOP, dw, 20)
				.build());

			itemBox = new EditBox(font, rx, cb - 20, rw - 22 - 36, 20, Component.literal("Step"));
			itemBox.setMaxLength(300);
			itemBox.setValue(itemDraft);
			itemBox.setResponder(v -> itemDraft = v);
			addRenderableWidget(itemBox);
			addItemButton = addRenderableWidget(Button.builder(Component.literal("+"), b -> submitItem())
				.bounds(rx + rw - 56, cb - 20, 20, 20)
				.build());
			addRenderableWidget(Button.builder(Component.literal("XYZ"), b -> insertCoordinates())
				.bounds(rx + rw - 34, cb - 20, 34, 20)
				.tooltip(Tooltip.create(Component.literal("Add where you are standing")))
				.build());
			updateItemBoxMode();
		}

		pinButton = Button.builder(Component.empty(), b -> togglePin()).build();
		updatePinLabel();
		addFooter(List.of(
			pinButton,
			Button.builder(Component.literal("Sync now"), b -> store.sync()).build(),
			Button.builder(Component.literal("Settings"), b -> switchView(View.SETTINGS)).build(),
			Button.builder(Component.literal("Done"), b -> onClose()).build()));
	}

	private void initSettings() {
		int bw = Math.min(220, width - 20);
		int bx = (width - bw) / 2;
		int y = TOP + 46;
		addRenderableWidget(Button.builder(hudLabel(), b -> {
			config.hudEnabled = !config.hudEnabled;
			config.save();
			b.setMessage(hudLabel());
		}).bounds(bx, y, bw, 20).build());
		addRenderableWidget(Button.builder(cornerLabel(), b -> {
			config.hudCorner = config.hudCorner == Config.HudCorner.TOP_LEFT ? Config.HudCorner.TOP_RIGHT : Config.HudCorner.TOP_LEFT;
			config.save();
			b.setMessage(cornerLabel());
		}).bounds(bx, y + 24, bw, 20).build());
		addRenderableWidget(Button.builder(linesLabel(), b -> {
			int[] choices = {3, 5, 8, 12};
			int next = choices[0];
			for (int i = 0; i < choices.length; i++) {
				if (choices[i] == config.hudMaxItems) next = choices[(i + 1) % choices.length];
			}
			config.hudMaxItems = next;
			config.save();
			b.setMessage(linesLabel());
		}).bounds(bx, y + 48, bw, 20).build());
		unlinkButton = addRenderableWidget(Button.builder(Component.literal("Unlink this game"), b -> {
			if (System.currentTimeMillis() < unlinkArmedUntil) {
				store.unlink();
				switchView(View.LINK);
			} else {
				unlinkArmedUntil = System.currentTimeMillis() + 3000;
				b.setMessage(Component.literal("Click again to unlink").withStyle(ChatFormatting.RED));
			}
		}).bounds(bx, y + 84, bw, 20).build());
		addFooter(List.of(Button.builder(Component.literal("Back"), b -> switchView(View.PLANS)).build()));
	}

	private Component hudLabel() {
		return Component.literal("Plan on screen: " + (config.hudEnabled ? "Shown" : "Hidden"));
	}

	private Component cornerLabel() {
		return Component.literal("Position: " + (config.hudCorner == Config.HudCorner.TOP_LEFT ? "Top left" : "Top right"));
	}

	private Component linesLabel() {
		return Component.literal("Steps shown: " + config.hudMaxItems);
	}

	/** Lays out footer buttons side by side, centred at the bottom. */
	private void addFooter(List<Button> buttons) {
		int n = buttons.size();
		int gap = 4;
		int bw = Math.min(100, (width - 2 * MARGIN - gap * (n - 1)) / n);
		int total = bw * n + gap * (n - 1);
		int x = (width - total) / 2;
		for (Button button : buttons) {
			button.setX(x);
			button.setY(height - 26);
			button.setWidth(bw);
			button.setHeight(20);
			addRenderableWidget(button);
			x += bw + gap;
		}
	}

	private void switchView(View next) {
		view = next;
		editingItemId = null;
		rebuildWidgets();
	}

	@Override
	public void tick() {
		super.tick();
		if (builtLinked != store.isLinked() || !Objects.equals(builtLinkCode, store.linkCode())) {
			rebuildWidgets();
		}
		long now = System.currentTimeMillis();
		if (deletePlanButton != null && deleteArmedUntil != 0 && now > deleteArmedUntil) {
			deleteArmedUntil = 0;
			deletePlanButton.setMessage(Component.literal("Delete plan"));
		}
		if (unlinkButton != null && unlinkArmedUntil != 0 && now > unlinkArmedUntil) {
			unlinkArmedUntil = 0;
			unlinkButton.setMessage(Component.literal("Unlink this game"));
		}
		if (view == View.PLANS && (selectedPlan() != null) != (itemBox != null)) {
			// Plans arrived from a sync, or the last one was deleted on your phone.
			rebuildWidgets();
		}
	}

	@Override
	public void onClose() {
		config.selectedPlanId = selectedPlanId == null ? "" : selectedPlanId;
		config.save();
		super.onClose();
	}

	// ------------------------------------------------------------------------------------------
	// Actions
	// ------------------------------------------------------------------------------------------

	private Plan selectedPlan() {
		Plan plan = store.findPlan(selectedPlanId);
		if (plan == null) {
			List<Plan> plans = store.plans();
			plan = plans.isEmpty() ? null : plans.get(0);
			selectedPlanId = plan == null ? null : plan.id;
		}
		return plan;
	}

	private void selectPlan(Plan plan) {
		if (plan.id.equals(selectedPlanId)) return;
		selectedPlanId = plan.id;
		editingItemId = null;
		itemScroll = 0;
		deleteArmedUntil = 0;
		rebuildWidgets();
	}

	private void createPlan() {
		String title = newPlanBox.getValue().trim();
		if (title.isEmpty()) return;
		newPlanDraft = "";
		Plan plan = store.createPlan(title);
		if (store.hudPlan() == null) {
			config.hudPlanId = plan.id; // the first plan goes on screen right away
			config.save();
		}
		selectedPlanId = null;
		selectPlan(plan);
		if (itemBox != null) setFocused(itemBox);
	}

	private void deletePlan() {
		Plan plan = selectedPlan();
		if (plan == null) return;
		if (System.currentTimeMillis() < deleteArmedUntil) {
			deleteArmedUntil = 0;
			store.deletePlan(plan);
			selectedPlanId = null;
			itemScroll = 0;
			rebuildWidgets();
		} else {
			deleteArmedUntil = System.currentTimeMillis() + 3000;
			deletePlanButton.setMessage(Component.literal("Sure?").withStyle(ChatFormatting.RED));
		}
	}

	private void submitItem() {
		Plan plan = selectedPlan();
		if (plan == null || itemBox == null) return;
		String text = itemBox.getValue().trim();
		if (editingItemId != null) {
			Item item = plan.findItem(editingItemId);
			if (item != null && !text.isEmpty() && !text.equals(item.text)) store.editItem(item, text);
			stopEditing();
			return;
		}
		if (text.isEmpty()) return;
		store.addItem(plan, text);
		itemBox.setValue("");
		itemDraft = "";
		// Scroll so the new step is visible.
		itemScroll = Double.MAX_VALUE;
	}

	private void startEditing(Item item) {
		editingItemId = item.id;
		itemBox.setValue(item.text);
		setFocused(itemBox);
		updateItemBoxMode();
	}

	private void stopEditing() {
		editingItemId = null;
		itemBox.setValue("");
		itemDraft = "";
		updateItemBoxMode();
	}

	private void updateItemBoxMode() {
		if (itemBox == null) return;
		boolean editing = editingItemId != null;
		itemBox.setHint(Component.literal(editing ? "Edit step (Enter saves, Esc cancels)" : "Add a step...").withStyle(ChatFormatting.DARK_GRAY));
		addItemButton.setMessage(Component.literal(editing ? "OK" : "+"));
		addItemButton.setTooltip(Tooltip.create(Component.literal(editing ? "Save step" : "Add step")));
	}

	private void insertCoordinates() {
		var player = Minecraft.getInstance().player;
		if (player == null || itemBox == null) return;
		String coords = "x " + player.getBlockX() + " y " + player.getBlockY() + " z " + player.getBlockZ();
		String value = itemBox.getValue();
		itemBox.setValue(value.isBlank() ? coords : value.stripTrailing() + " " + coords);
		setFocused(itemBox);
	}

	private void togglePin() {
		Plan plan = selectedPlan();
		if (plan == null) return;
		if (plan.id.equals(config.hudPlanId) && config.hudEnabled) {
			config.hudEnabled = false;
		} else {
			config.hudPlanId = plan.id;
			config.hudEnabled = true;
		}
		config.save();
		updatePinLabel();
	}

	private void updatePinLabel() {
		if (pinButton == null) return;
		Plan plan = selectedPlan();
		boolean pinned = plan != null && plan.id.equals(config.hudPlanId) && config.hudEnabled;
		pinButton.setMessage(Component.literal(pinned ? "On screen ✔" : "Show on screen"));
		pinButton.setTooltip(Tooltip.create(Component.literal(pinned
			? "This plan is shown while you play. Click to hide it."
			: "Show this plan's steps while you play")));
		pinButton.active = plan != null;
	}

	// ------------------------------------------------------------------------------------------
	// Input
	// ------------------------------------------------------------------------------------------

	@Override
	public boolean keyPressed(KeyEvent event) {
		if (event.isConfirmation()) {
			if (newPlanBox != null && getFocused() == newPlanBox) {
				createPlan();
				return true;
			}
			if (itemBox != null && getFocused() == itemBox) {
				submitItem();
				return true;
			}
			if (serverBox != null && getFocused() == serverBox) {
				store.setServer(serverBox.getValue());
				serverDraft = null;
				store.startLink();
				rebuildWidgets();
				return true;
			}
		}
		if (event.isEscape() && editingItemId != null) {
			stopEditing();
			return true;
		}
		return super.keyPressed(event);
	}

	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (super.mouseClicked(event, doubleClick)) return true;
		if (view != View.PLANS || !(event.isLeftMouse() || event.isRightMouse())) return false;
		double mx = event.x();
		double my = event.y();

		// Plan list
		int lw = leftWidth();
		if (Ui.inside(mx, my, MARGIN, planListTop(), lw, planListBottom() - planListTop())) {
			int index = (int) ((my - planListTop() + planScroll) / ROW);
			List<Plan> plans = store.plans();
			if (index >= 0 && index < plans.size() && event.isLeftMouse()) {
				setFocused(null);
				selectPlan(plans.get(index));
				return true;
			}
			return false;
		}

		// Steps
		Plan plan = selectedPlan();
		int rx = rightX();
		int rw = rightWidth();
		if (plan != null && Ui.inside(mx, my, rx, itemsTop(), rw, itemsBottom() - itemsTop())) {
			List<Item> items = plan.itemsForDisplay();
			int index = (int) ((my - itemsTop() + itemScroll) / ROW);
			if (index < 0 || index >= items.size()) return false;
			Item item = items.get(index);
			if (event.isRightMouse()) {
				startEditing(item);
			} else if (mx >= rx + rw - 14) {
				if (item.id.equals(editingItemId)) stopEditing();
				store.deleteItem(plan, item);
			} else {
				setFocused(null);
				store.setDone(item, !item.done);
			}
			return true;
		}
		return false;
	}

	@Override
	public boolean mouseScrolled(double mx, double my, double scrollX, double scrollY) {
		if (view == View.PLANS) {
			if (Ui.inside(mx, my, MARGIN, planListTop(), leftWidth(), planListBottom() - planListTop())) {
				planScroll -= scrollY * ROW * 2;
				return true;
			}
			if (Ui.inside(mx, my, rightX(), itemsTop(), rightWidth(), itemsBottom() - itemsTop())) {
				itemScroll -= scrollY * ROW * 2;
				return true;
			}
		}
		return super.mouseScrolled(mx, my, scrollX, scrollY);
	}

	// ------------------------------------------------------------------------------------------
	// Drawing
	// ------------------------------------------------------------------------------------------

	@Override
	public void extractRenderState(GuiGraphicsExtractor g) {
		g.centeredText(font, Component.literal("NotedAway").withStyle(ChatFormatting.BOLD), width / 2, 8, Ui.WHITE);
		String status = store.isLinked() ? store.statusText() : "Not linked yet";
		g.centeredText(font, Ui.ellipsize(font, status, width - 16), width / 2, 19, store.hasProblem() ? Ui.YELLOW : Ui.GRAY);

		switch (view) {
			case LINK -> drawLink(g);
			case PLANS -> drawPlans(g);
			case SETTINGS -> drawSettings(g);
		}
		super.extractRenderState(g);
	}

	private void drawLink(GuiGraphicsExtractor g) {
		int pw = Math.min(300, width - 20);
		int px = (width - pw) / 2;
		int y = TOP + 4;
		if (store.linkCode() == null) {
			g.textWithWordWrap(font, FormattedText.of("Link this game to your NotedAway account to see and check off your plans here. "
				+ "You sign in with Google in the NotedAway app, not in Minecraft."), px, y, pw, Ui.LIGHT);
			g.text(font, "Server", px, TOP + 34, Ui.GRAY, true);
			String message = store.linkMessage();
			if (message != null) g.textWithWordWrap(font, FormattedText.of(message), px, TOP + 96, pw, Ui.YELLOW);
			return;
		}
		g.centeredText(font, "Your link code", width / 2, y, Ui.GRAY);
		var pose = g.pose();
		pose.pushMatrix();
		pose.scale(2f, 2f);
		g.centeredText(font, Component.literal(store.linkCode()).withStyle(ChatFormatting.BOLD), width / 4, (y + 14) / 2, Ui.GREEN);
		pose.popMatrix();
		g.textWithWordWrap(font, FormattedText.of("On your phone: open NotedAway, tap your account picture, choose Link Minecraft and type the code. "
			+ "Or open the link on this computer."), px, y + 40, pw, Ui.LIGHT);
		long left = store.linkSecondsLeft();
		g.centeredText(font, String.format("Waiting for you to confirm... (expires in %d:%02d)", left / 60, left % 60),
			width / 2, TOP + 138, Ui.GRAY);
	}

	private void drawSettings(GuiGraphicsExtractor g) {
		int bw = Math.min(220, width - 20);
		int bx = (width - bw) / 2;
		g.text(font, Ui.ellipsize(font, "Linked to " + (config.account.isEmpty() ? "your account" : config.account), bw), bx, TOP + 4, Ui.LIGHT, true);
		g.text(font, Ui.ellipsize(font, "Server: " + config.server, bw), bx, TOP + 16, Ui.GRAY, true);
		g.text(font, "Plan on screen while you play", bx, TOP + 34, Ui.GRAY, true);
	}

	private void drawPlans(GuiGraphicsExtractor g) {
		int mx = g.mouseX();
		int my = g.mouseY();
		drawPlanList(g, mx, my);

		Plan plan = selectedPlan();
		int rx = rightX();
		int rw = rightWidth();
		g.fill(rx - 4, TOP, width - 4, itemsBottom(), Ui.PANEL);
		if (plan == null) {
			g.textWithWordWrap(font, FormattedText.of("No plans yet. Type a name on the left (like \"Iron farm\") and press Enter."),
				rx, TOP + 6, rw, Ui.GRAY);
			return;
		}

		int titleWidth = rw - (deletePlanButton != null ? deletePlanButton.getWidth() + 6 : 0);
		g.text(font, Component.literal(Ui.ellipsize(font, plan.title, titleWidth)).withStyle(ChatFormatting.BOLD), rx, TOP + 6, Ui.WHITE, true);
		int done = plan.doneCount();
		int total = plan.items.size();
		g.text(font, total == 0 ? "No steps yet" : done + " of " + total + " done", rx, TOP + 24, Ui.GRAY, false);
		int y = TOP + 35;
		if (!plan.note.isBlank()) {
			for (FormattedCharSequence line : noteLines(plan)) {
				g.text(font, line, rx, y, Ui.YELLOW, false);
				y += 10;
			}
		}

		drawItems(g, plan, rx, rw, mx, my);
	}

	private void drawPlanList(GuiGraphicsExtractor g, int mx, int my) {
		int lw = leftWidth();
		int top = planListTop();
		int bottom = planListBottom();
		List<Plan> plans = store.plans();
		planScroll = Math.clamp(planScroll, 0, Math.max(0, plans.size() * ROW - (bottom - top)));

		g.fill(MARGIN, top, MARGIN + lw, bottom, Ui.PANEL);
		g.enableScissor(MARGIN, top, MARGIN + lw, bottom);
		for (int i = 0; i < plans.size(); i++) {
			Plan plan = plans.get(i);
			int y = top + i * ROW - (int) planScroll;
			if (y + ROW < top || y > bottom) continue;
			boolean selected = plan.id.equals(selectedPlanId);
			boolean hovered = Ui.inside(mx, my, MARGIN, Math.max(y, top), lw, ROW) && my < bottom;
			if (selected) g.fill(MARGIN, y, MARGIN + lw, y + ROW, Ui.SELECTED);
			else if (hovered) g.fill(MARGIN, y, MARGIN + lw, y + ROW, Ui.HOVER);
			if (plan.id.equals(config.hudPlanId) && config.hudEnabled) g.fill(MARGIN, y + 2, MARGIN + 2, y + ROW - 2, Ui.GREEN);

			String count = plan.items.isEmpty() ? "" : plan.doneCount() + "/" + plan.items.size();
			int countWidth = font.width(count);
			g.text(font, Ui.ellipsize(font, plan.title, lw - countWidth - 14), MARGIN + 5, y + 3, selected ? Ui.WHITE : Ui.LIGHT, false);
			g.text(font, count, MARGIN + lw - countWidth - 4, y + 3, Ui.GRAY, false);
		}
		g.disableScissor();
		if (plans.isEmpty()) {
			g.textWithWordWrap(font, FormattedText.of("Your plans show up here."), MARGIN + 5, top + 4, lw - 10, Ui.DARK_GRAY);
		}
	}

	private void drawItems(GuiGraphicsExtractor g, Plan plan, int rx, int rw, int mx, int my) {
		int top = itemsTop();
		int bottom = itemsBottom();
		List<Item> items = plan.itemsForDisplay();
		itemScroll = Math.clamp(itemScroll, 0, Math.max(0, items.size() * ROW - (bottom - top)));

		g.enableScissor(rx, top, rx + rw, bottom);
		Item hoveredItem = null;
		int textWidth = rw - Ui.BOX - 22;
		for (int i = 0; i < items.size(); i++) {
			Item item = items.get(i);
			int y = top + i * ROW - (int) itemScroll;
			if (y + ROW < top || y > bottom) continue;
			boolean hovered = Ui.inside(mx, my, rx, Math.max(y, top), rw, ROW) && my < bottom;
			boolean editing = item.id.equals(editingItemId);
			if (editing) g.fill(rx, y, rx + rw, y + ROW, 0x40F3D48B);
			else if (hovered) g.fill(rx, y, rx + rw, y + ROW, Ui.HOVER);

			Ui.checkbox(g, rx + 3, y + 3, item.done);
			String text = Ui.ellipsize(font, item.text, textWidth);
			Component line = item.done
				? Component.literal(text).withStyle(ChatFormatting.STRIKETHROUGH)
				: Component.literal(text);
			g.text(font, line, rx + Ui.BOX + 8, y + 3, item.done ? Ui.DARK_GRAY : Ui.LIGHT, false);

			if (hovered) {
				boolean onDelete = mx >= rx + rw - 14;
				g.text(font, "✕", rx + rw - 10, y + 3, onDelete ? Ui.RED : Ui.GRAY, false);
				hoveredItem = item;
			}
		}
		g.disableScissor();

		if (items.isEmpty()) {
			g.text(font, "Add the first step below.", rx, top + 3, Ui.DARK_GRAY, false);
		}
		if (hoveredItem != null) {
			if (mx >= rx + rw - 14) {
				g.setTooltipForNextFrame(font, Component.literal("Delete this step"), mx, my);
			} else if (font.width(hoveredItem.text) > textWidth) {
				g.setTooltipForNextFrame(font, Component.literal(hoveredItem.text), mx, my);
			}
		}
	}
}
