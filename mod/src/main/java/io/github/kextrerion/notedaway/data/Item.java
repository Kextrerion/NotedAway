package io.github.kextrerion.notedaway.data;

import java.util.Comparator;

/** One step of a plan. */
public final class Item {
	public String id;
	public String planId;
	public String text = "";
	public boolean done;
	public double position;
	public long createdAt;
	public long updatedAt;

	public static final Comparator<Item> ORDER = Comparator.<Item>comparingDouble(i -> i.position).thenComparingLong(i -> i.createdAt);
}
