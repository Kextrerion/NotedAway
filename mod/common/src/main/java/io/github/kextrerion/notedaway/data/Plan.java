package io.github.kextrerion.notedaway.data;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** A plan as the server sends it. Public fields so Gson can fill them in. */
public final class Plan {
	public String id;
	public String title = "";
	public String note = "";
	public double position;
	public long createdAt;
	public long updatedAt;
	public List<Item> items = new ArrayList<>();

	public static final Comparator<Plan> ORDER = Comparator.<Plan>comparingDouble(p -> p.position).thenComparingLong(p -> p.createdAt);

	public int doneCount() {
		int n = 0;
		for (Item item : items) {
			if (item.done) n++;
		}
		return n;
	}

	/** Open steps first, then done ones, each in list order. */
	public List<Item> itemsForDisplay() {
		List<Item> sorted = new ArrayList<>(items);
		sorted.sort(Comparator.<Item, Boolean>comparing(i -> i.done).thenComparing(Item.ORDER));
		return sorted;
	}

	public Item findItem(String itemId) {
		for (Item item : items) {
			if (item.id.equals(itemId)) return item;
		}
		return null;
	}
}
