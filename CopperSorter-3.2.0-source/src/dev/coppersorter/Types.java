package dev.coppersorter;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;

import java.util.*;

record Pos(int x, int y, int z) {
	static Pos parse(String s) {
		String[] p = s.split(",");
		return new Pos(Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim()), Integer.parseInt(p[2].trim()));
	}
	String str() { return x + "," + y + "," + z; }
	Location center(World w) { return new Location(w, x + 0.5, y + 0.5, z + 0.5); }
}

/** What a chest is for: either a whole category ("ores") or exactly one item type (DIAMOND). */
record Slot(String cat, Material mat) {
	static Slot cat(String c) { return new Slot(c, null); }
	static Slot item(Material m) { return new Slot(null, m); }
	String label() { return mat != null ? "item:" + mat.name().toLowerCase() : cat; }
	String serialize() { return mat != null ? "I:" + mat.name() : "C:" + cat; }
	static Slot parse(String s) {
		if (s.startsWith("I:")) {
			Material m = Material.matchMaterial(s.substring(2));
			return m == null ? null : item(m);
		}
		if (s.startsWith("C:")) return cat(s.substring(2));
		return null;
	}
}

record Compact(Material mat, Pos target) {}

final class Fetch {
	final UUID player;
	final String playerName;
	final Material mat;
	int remaining;
	final int total;
	int delivered;
	Pos chest;            // when set, the items go to this chest/furnace instead of a player
	int mode;             // 0 = chest, 1 = furnace input, 2 = furnace fuel
	boolean waitingRemote;
	ItemStack template;   // when set, only this exact version of the item (enchantments, name) is wanted
	final long created = System.currentTimeMillis();
	boolean warned;
	static Fetch toChest(Material mat, int amount, Pos chest, int mode) {
		Fetch f = new Fetch(null, "golems", mat, amount);
		f.chest = chest;
		f.mode = mode;
		return f;
	}
	Fetch(UUID player, String playerName, Material mat, int amount) {
		this.player = player; this.playerName = playerName; this.mat = mat; this.remaining = amount; this.total = amount;
	}
}

final class CraftReq {
	final Material mat;
	int remaining;
	int made;
	final UUID player;
	final String playerName;
	final boolean give;
	final boolean auto;
	CraftReq(Material mat, int amount, UUID player, String playerName, boolean give, boolean auto) {
		this.mat = mat; this.remaining = amount; this.player = player; this.playerName = playerName;
		this.give = give; this.auto = auto;
	}
}

/** A walking route made with the path stick. dir: 0 both ways, 1 forward only, 2 reverse only. */
final class Route {
	final String name;
	String world;
	int dir;
	final List<Pos> points = new ArrayList<>();
	Route(String name, String world) { this.name = name; this.world = world; }
	double length() {
		double d = 0;
		for (int i = 1; i < points.size(); i++) {
			Pos a = points.get(i - 1), b = points.get(i);
			d += Math.sqrt(Math.pow(a.x() - b.x(), 2) + Math.pow(a.y() - b.y(), 2) + Math.pow(a.z() - b.z(), 2));
		}
		return d;
	}
}

/** Chests outside the room (a farm, say) that golems may take items from. */
final class Outpost {
	final String name;
	String room;
	String world;
	final Set<Pos> chests = new LinkedHashSet<>();
	final Set<Material> allowed = new LinkedHashSet<>();
	final Map<Material, Integer> keep = new LinkedHashMap<>();
	Outpost(String name, String room, String world) { this.name = name; this.room = room; this.world = world; }
}

final class PullReq {
	final Material mat;
	int remaining;
	final boolean manual;
	PullReq(Material mat, int remaining, boolean manual) { this.mat = mat; this.remaining = remaining; this.manual = manual; }
}

record Compress(Material result, int per, int resultAmount) {}
