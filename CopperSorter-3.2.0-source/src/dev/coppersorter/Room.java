package dev.coppersorter;

import com.destroystokyo.paper.entity.Pathfinder;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Nameable;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Barrel;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.Furnace;
import org.bukkit.block.ShulkerBox;
import org.bukkit.inventory.FurnaceInventory;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.entity.CopperGolem;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One sorting room: its corners, its chests, its golems and all of the work they do. */
final class Room {
	private static final Pattern ITEM_TAG = Pattern.compile("\\[item:([a-z0-9_:]+)]");

	enum Kind { KEEP, INPUT, SLOT, NORMAL }
	record Role(Kind kind, Slot slot) {}
	enum St { IDLE, TO_SOURCE, TO_DEST, TO_ITEM, TO_PLAYER, TO_OUTPUT, TO_TABLE, TO_HOME }
	enum Job { SORT, MISPLACED, COMPACT, FETCH, DROPPED, CRAFT, REMOTE, COLLECT }

	final class Worker {
		St st = St.IDLE;
		Job job;
		Pos source, dest;
		UUID itemId;
		Fetch fetch;
		Compact compactJob;
		ItemStack carried;
		long deadline;
		int pathFails, sinceMove = 99, anim;
		long idleTicks;
		Location last, lastLoc;
		long stillTicks;
		int rescues;
		final List<ItemStack> extras = new ArrayList<>();
		CraftReq craft, craftReq;
		Pos outDest;
		PullReq pull;
		boolean trip;
		final Set<Long> tickets = new HashSet<>();
		Deque<Location> plan;
		boolean planned;
	}

	final CopperSorterPlugin plugin;
	final String name;
	String worldName;
	Pos c1, c2, home, output, craftTable, surplusChest;
	final Map<Pos, Map<Material, Integer>> restock = new LinkedHashMap<>();
	final Set<Pos> furnaces = new LinkedHashSet<>();
	final Set<Pos> terminals = new LinkedHashSet<>();
	private final Set<Pos> collectNeeded = new HashSet<>();
	private final Deque<PullReq> pullQueue = new ArrayDeque<>();
	private final Map<Pos, Long> outpostBlacklist = new HashMap<>();
	private final Deque<CraftReq> craftQueue = new ArrayDeque<>();
	final Map<Pos, Slot> assigned = new HashMap<>();
	final Set<Pos> keepSet = new HashSet<>(), inputSet = new HashSet<>(), prioritySet = new HashSet<>();

	private final List<Pos> containers = new ArrayList<>();
	private final Map<Pos, Role> roleCache = new HashMap<>();
	private final Set<Pos> work = new HashSet<>();
	private final Map<Pos, Compact> compact = new HashMap<>();
	private final Set<Pos> claimedSources = new HashSet<>();
	private final Map<Pos, Long> blacklist = new HashMap<>();
	private final Map<UUID, Worker> workers = new HashMap<>();
	private final Deque<Fetch> fetches = new ArrayDeque<>();
	private final Set<UUID> claimedItems = new HashSet<>();
	private final Set<UUID> noCollide = new HashSet<>();
	private final Set<Pos> urgent = new HashSet<>();
	private final Set<Pos> drain = new HashSet<>();
	private final Map<Pos, Long> firstSeen = new HashMap<>();
	private final Map<UUID, Long> ignoreItems = new HashMap<>();
	private final Set<Slot> slotsWithRoom = new HashSet<>();
	private final LinkedHashSet<Pos> tidyQueue = new LinkedHashSet<>();
	private final Map<String, Integer> usage = new TreeMap<>();
	private boolean claimableExists;
	private int tidyCursor;
	private long clock, nextScan, nextSpawn, lastBacklog;

	Room(CopperSorterPlugin plugin, String name) {
		this.plugin = plugin;
		this.name = name;
	}

	// ---------------------------------------------------------------- geometry

	boolean hasRoom() { return worldName != null && c1 != null && c2 != null; }
	World world() { return worldName == null ? null : plugin.getServer().getWorld(worldName); }
	private int pad() { return Math.max(0, plugin.getConfig().getInt("vertical-padding", 20)); }

	boolean inRoom(Location l) {
		if (!hasRoom() || l.getWorld() == null || !l.getWorld().getName().equals(worldName)) return false;
		int pad = pad();
		return l.getX() >= Math.min(c1.x(), c2.x()) && l.getX() < Math.max(c1.x(), c2.x()) + 1
			&& l.getY() >= Math.min(c1.y(), c2.y()) - pad && l.getY() < Math.max(c1.y(), c2.y()) + 1 + pad
			&& l.getZ() >= Math.min(c1.z(), c2.z()) && l.getZ() < Math.max(c1.z(), c2.z()) + 1;
	}

	private boolean inRoom(int x, int y, int z) {
		int pad = pad();
		return x >= Math.min(c1.x(), c2.x()) && x <= Math.max(c1.x(), c2.x())
			&& y >= Math.min(c1.y(), c2.y()) - pad && y <= Math.max(c1.y(), c2.y()) + pad
			&& z >= Math.min(c1.z(), c2.z()) && z <= Math.max(c1.z(), c2.z());
	}

	// ---------------------------------------------------------------- chest access

	private static Inventory invOf(BlockState s) {
		if (s instanceof Chest c) return c.getBlockInventory();
		if (s instanceof Barrel b) return b.getInventory();
		return null;
	}

	Inventory inv(Pos p) {
		World w = world();
		if (w == null || !w.isChunkLoaded(p.x() >> 4, p.z() >> 4)) return null;
		return invOf(w.getBlockAt(p.x(), p.y(), p.z()).getState(false));
	}

	private boolean isStorage(Pos p) { return inv(p) != null || furnaceInv(p) != null; }

	private Player playerOf(Fetch f) {
		return f == null || f.player == null ? null : plugin.getServer().getPlayer(f.player);
	}

	/** The whole inventory (both halves of a double chest) for chests that golems fill on purpose. */
	private Inventory fullInv(Pos p) {
		World w = world();
		if (w == null || !w.isChunkLoaded(p.x() >> 4, p.z() >> 4)) return null;
		BlockState s = w.getBlockAt(p.x(), p.y(), p.z()).getState(false);
		if (s instanceof Chest c) return c.getInventory();
		if (s instanceof Barrel b) return b.getInventory();
		return null;
	}

	FurnaceInventory furnaceInv(Pos p) {
		World w = world();
		if (w == null || !w.isChunkLoaded(p.x() >> 4, p.z() >> 4)) return null;
		BlockState s = w.getBlockAt(p.x(), p.y(), p.z()).getState(false);
		return s instanceof Furnace f ? f.getInventory() : null;
	}

	private ItemStack putInFurnace(FurnaceInventory fi, ItemStack s, int mode) {
		ItemStack cur = mode == 1 ? fi.getSmelting() : fi.getFuel();
		if (cur == null || cur.getType().isAir()) {
			if (mode == 1) fi.setSmelting(s); else fi.setFuel(s);
			return null;
		}
		if (!cur.isSimilar(s)) return s;
		int move = Math.min(s.getAmount(), cur.getMaxStackSize() - cur.getAmount());
		if (move <= 0) return s;
		cur.setAmount(cur.getAmount() + move);
		if (mode == 1) fi.setSmelting(cur); else fi.setFuel(cur);
		if (move >= s.getAmount()) return null;
		ItemStack rest = s.clone();
		rest.setAmount(s.getAmount() - move);
		return rest;
	}

	@SuppressWarnings("deprecation")
	private String nameOf(Pos p) {
		World w = world();
		if (w == null || !w.isChunkLoaded(p.x() >> 4, p.z() >> 4)) return "";
		BlockState s = w.getBlockAt(p.x(), p.y(), p.z()).getState(false);
		if (s instanceof Nameable n) {
			String nm = n.getCustomName();
			if (nm != null) return nm.toLowerCase();
		}
		return "";
	}

	private Role computeRole(Pos p) {
		if (keepSet.contains(p)) return new Role(Kind.KEEP, null);
		if (inputSet.contains(p)) return new Role(Kind.INPUT, null);
		String nm = nameOf(p);
		if (!nm.isEmpty()) {
			if (nm.contains(plugin.keepTag())) return new Role(Kind.KEEP, null);
			if (nm.contains(plugin.inputTag())) return new Role(Kind.INPUT, null);
			Matcher m = ITEM_TAG.matcher(nm);
			if (m.find()) {
				Material mat = Material.matchMaterial(m.group(1));
				if (mat != null) return new Role(Kind.SLOT, Slot.item(mat));
			}
			for (String c : plugin.allCategories()) if (nm.contains("[" + c + "]")) return new Role(Kind.SLOT, Slot.cat(c));
		}
		Slot s = assigned.get(p);
		if (s != null) return new Role(Kind.SLOT, s);
		return new Role(Kind.NORMAL, null);
	}

	Role role(Pos p) {
		Role r = roleCache.get(p);
		return r != null ? r : computeRole(p);
	}

	private boolean hasPriorityTag(Pos p) { return prioritySet.contains(p) || nameOf(p).contains(plugin.priorityTag()); }

	/** The chest block(s) at this position: one for a single chest or barrel, two for a double chest. */
	List<Pos> halves(Pos p) {
		List<Pos> out = new ArrayList<>();
		World w = world();
		if (w == null) return out;
		BlockState s = w.getBlockAt(p.x(), p.y(), p.z()).getState(false);
		if (invOf(s) == null) return out;
		out.add(p);
		if (s instanceof Chest c && c.getInventory().getHolder() instanceof DoubleChest dc) {
			for (InventoryHolder h : new InventoryHolder[]{dc.getLeftSide(), dc.getRightSide()}) {
				if (h instanceof Chest ch) {
					Pos q = new Pos(ch.getX(), ch.getY(), ch.getZ());
					if (!out.contains(q)) out.add(q);
				}
			}
		}
		return out;
	}

	/** what: keep | input | first | assign | clear.  Returns a message for the player. */
	String setChestRole(List<Pos> chests, String what, String arg) {
		Slot slot = null;
		if (what.equals("assign")) {
			if (arg == null) return "Say what it is for: /sorter chest assign <category or item:name>";
			if (arg.toLowerCase().startsWith("item:")) {
				Material m = Material.matchMaterial(arg.substring(5));
				if (m == null) return "Unknown item '" + arg.substring(5) + "'.";
				slot = Slot.item(m);
			} else if (plugin.allCategories().contains(arg.toLowerCase())) {
				slot = Slot.cat(arg.toLowerCase());
			} else {
				return "Unknown category '" + arg + "'. Categories: " + String.join(", ", plugin.allCategories());
			}
		}
		for (Pos p : chests) {
			if (!what.equals("first")) { keepSet.remove(p); inputSet.remove(p); assigned.remove(p); }
			switch (what) {
				case "keep" -> keepSet.add(p);
				case "input" -> inputSet.add(p);
				case "first" -> prioritySet.add(p);
				case "assign" -> assigned.put(p, slot);
				case "clear" -> prioritySet.remove(p);
				default -> { }
			}
			roleCache.put(p, computeRole(p));
		}
		plugin.markDirty();
		return switch (what) {
			case "keep" -> "Chest marked KEEP - golems will never touch it.";
			case "input" -> "Chest marked INPUT - golems will always empty it.";
			case "first" -> "Chest will be emptied before other messy chests.";
			case "assign" -> "Chest assigned to " + slot.label() + ".";
			default -> "Chest reset - golems treat it like any normal chest again.";
		};
	}

	private static boolean isEmpty(Inventory inv) {
		for (ItemStack s : inv.getStorageContents()) if (s != null && !s.getType().isAir()) return false;
		return true;
	}

	private static boolean hasSpace(Inventory inv, ItemStack stack) {
		for (ItemStack c : inv.getStorageContents()) {
			if (c == null || c.getType().isAir()) return true;
			if (c.isSimilar(stack) && c.getAmount() < c.getMaxStackSize()) return true;
		}
		return false;
	}

	private static double usedFraction(Inventory inv) {
		ItemStack[] c = inv.getStorageContents();
		if (c.length == 0) return 1;
		int used = 0;
		for (ItemStack s : c) if (s != null && !s.getType().isAir()) used++;
		return used / (double) c.length;
	}

	private static boolean hasFreeSlot(Inventory inv) {
		for (ItemStack c : inv.getStorageContents()) if (c == null || c.getType().isAir()) return true;
		return false;
	}

	private boolean hasMovable(Inventory inv) {
		for (ItemStack s : inv.getStorageContents()) {
			if (s != null && !s.getType().isAir() && !plugin.neverMove().contains(s.getType())) return true;
		}
		return false;
	}

	// ---------------------------------------------------------------- slot logic

	List<Slot> chain(ItemStack s) {
		String cat = plugin.categoryOf(s);
		List<Slot> c = new ArrayList<>();
		if (cat.equals("review")) { c.add(Slot.cat("review")); c.add(Slot.cat("misc")); return c; }
		String mode = plugin.mode();
		boolean item = mode.equals("item") || (mode.equals("smart") && plugin.dedicated().contains(s.getType()));
		if (item) c.add(Slot.item(s.getType()));
		c.add(Slot.cat(cat));
		if (!cat.equals("misc")) c.add(Slot.cat("misc"));
		return c;
	}

	private boolean available(Slot x) {
		return slotsWithRoom.contains(x) || (plugin.getConfig().getBoolean("auto-claim-chests", true) && claimableExists);
	}

	private boolean isMisplaced(ItemStack s, Slot chestSlot) {
		for (Slot x : chain(s)) {
			if (x.equals(chestSlot)) return false;
			if (available(x)) return true;
		}
		return false;
	}

	private boolean hasMisplaced(Inventory inv, Slot chestSlot) {
		for (ItemStack s : inv.getStorageContents()) {
			if (s == null || s.getType().isAir() || plugin.neverMove().contains(s.getType())) continue;
			if (isMisplaced(s, chestSlot)) return true;
		}
		return false;
	}

	private Pos findIn(Slot slot, ItemStack stack, Location from, boolean claim) {
		boolean fullest = plugin.fullestFirst();
		Pos best = null, fallback = null;
		double bk = Double.MAX_VALUE, fk = Double.MAX_VALUE;
		for (Pos p : containers) {
			Role r = role(p);
			if (r.kind() != Kind.SLOT || !r.slot().equals(slot) || drain.contains(p)) continue;
			Inventory in = inv(p);
			if (in == null || !hasSpace(in, stack)) continue;
			double d = from.distanceSquared(p.center(from.getWorld()));
			double key = fullest ? (1.0 - usedFraction(in)) * 1_000_000.0 + d : d;
			if (blacklisted(p)) { if (key < fk) { fk = key; fallback = p; } continue; }
			if (key < bk) { bk = key; best = p; }
		}
		if (best != null) return best;
		// a chest that merely failed once recently is still "the" chest for this category: never open a second one just for that
		if (fallback != null && plugin.getConfig().getBoolean("one-chest-per-category", true)) return fallback;
		if (!claim) return null;

		if (plugin.getConfig().getBoolean("auto-claim-chests", true)) {
			double bd = Double.MAX_VALUE;
			for (Pos p : containers) {
				if (blacklisted(p) || claimedSources.contains(p)) continue;
				if (role(p).kind() != Kind.NORMAL) continue;
				Inventory in = inv(p);
				if (in == null || !isEmpty(in)) continue;
				double d = from.distanceSquared(p.center(from.getWorld()));
				if (d < bd) { bd = d; best = p; }
			}
			if (best != null) {
				assigned.put(best, slot);
				roleCache.put(best, new Role(Kind.SLOT, slot));
				plugin.markDirty();
				return best;
			}
		}
		return null;
	}

	private Pos findDest(ItemStack stack, Location from) {
		List<Slot> ch = chain(stack);
		for (Slot sl : ch) {
			Pos p = findIn(sl, stack, from, true);
			if (p != null) return p;
		}
		plugin.alert("nospace:" + ch.get(0).label(), "[" + name + "] No chest with space for '" + ch.get(0).label()
			+ "' and no empty chest left to claim. Add empty chests to the room.");
		return null;
	}

	// ---------------------------------------------------------------- scanning

	private boolean blacklisted(Pos p) {
		Long t = blacklist.get(p);
		return t != null && t > System.currentTimeMillis();
	}

	private void blacklist(Pos p) {
		blacklist.put(p, System.currentTimeMillis() + plugin.getConfig().getLong("blacklist-seconds", 60) * 1000L);
	}

	void refresh() {
		containers.clear();
		roleCache.clear();
		work.clear();
		compact.clear();
		collectNeeded.clear();
		slotsWithRoom.clear();
		usage.clear();
		claimableExists = false;
		World w = world();
		if (w == null || !hasRoom()) return;

		int minCx = Math.min(c1.x(), c2.x()) >> 4, maxCx = Math.max(c1.x(), c2.x()) >> 4;
		int minCz = Math.min(c1.z(), c2.z()) >> 4, maxCz = Math.max(c1.z(), c2.z()) >> 4;
		for (int cx = minCx; cx <= maxCx; cx++) {
			for (int cz = minCz; cz <= maxCz; cz++) {
				if (!w.isChunkLoaded(cx, cz)) continue;
				Chunk chunk = w.getChunkAt(cx, cz);
				for (BlockState s : chunk.getTileEntities(false)) {
					if (invOf(s) == null || !inRoom(s.getX(), s.getY(), s.getZ())) continue;
					containers.add(new Pos(s.getX(), s.getY(), s.getZ()));
				}
			}
		}
		for (Pos p : containers) roleCache.put(p, computeRole(p));

		Set<Pos> present = new HashSet<>(containers);
		boolean changed = assigned.keySet().removeIf(p ->
			w.isChunkLoaded(p.x() >> 4, p.z() >> 4) && !present.contains(p) && !isStorage(p));
		if (changed) plugin.markDirty();

		// pass 1: where is there room?
		Map<Slot, List<Pos>> groups = new HashMap<>();
		for (Pos p : containers) {
			Role r = role(p);
			Inventory in = inv(p);
			if (in == null) continue;
			if (r.kind() == Kind.NORMAL && isEmpty(in)) claimableExists = true;
			if (r.kind() == Kind.SLOT) {
				groups.computeIfAbsent(r.slot(), k -> new ArrayList<>()).add(p);
				if (hasFreeSlot(in)) slotsWithRoom.add(r.slot());
			}
		}

		// pass 2: what has work to do?
		boolean fix = plugin.getConfig().getBoolean("fix-misfiled", true);
		for (Pos p : containers) {
			Role r = role(p);
			Inventory in = inv(p);
			if (in == null) continue;
			switch (r.kind()) {
				case INPUT, NORMAL -> { if (hasMovable(in)) work.add(p); }
				case SLOT -> {
					if (fix && hasMisplaced(in, r.slot())) work.add(p);
					else if (plugin.getConfig().getBoolean("unpack-shulkers", true) && hasFilledShulker(in)) work.add(p);
				}
				default -> { }
			}
		}

		// merge duplicate category chests: empty the emptiest automatic chest when the others have room for it
		drain.clear();
		if (plugin.getConfig().getBoolean("consolidate-chests", true)) {
			for (Map.Entry<Slot, List<Pos>> ge : groups.entrySet()) {
				if (ge.getValue().size() < 2) continue;
				Map<Pos, int[]> st = new HashMap<>();
				for (Pos p : ge.getValue()) {
					Inventory in = inv(p);
					if (in == null) continue;
					int used = 0, free = 0;
					for (ItemStack it : in.getStorageContents()) { if (it != null && !it.getType().isAir()) used++; else free++; }
					st.put(p, new int[]{used, free});
				}
				Pos donor = null;
				int donorUsed = Integer.MAX_VALUE;
				for (Map.Entry<Pos, int[]> e : st.entrySet()) {
					if (!ge.getKey().equals(assigned.get(e.getKey()))) continue;
					if (e.getValue()[0] < donorUsed) { donorUsed = e.getValue()[0]; donor = e.getKey(); }
				}
				if (donor == null) continue;
				int freeOthers = 0;
				for (Map.Entry<Pos, int[]> e : st.entrySet()) if (!e.getKey().equals(donor)) freeOthers += e.getValue()[1];
				if (donorUsed == 0) {
					assigned.remove(donor);
					roleCache.put(donor, new Role(Kind.NORMAL, null));
					plugin.markDirty();
				} else if (donorUsed + 2 <= freeOthers) {
					drain.add(donor);
					work.add(donor);
				}
			}
		}

		long seenNow = System.currentTimeMillis();
		for (Pos p : work) firstSeen.putIfAbsent(p, seenNow);
		firstSeen.keySet().removeIf(p -> !work.contains(p));
		urgent.removeIf(p -> !work.contains(p) && !claimedSources.contains(p));

		// category fullness for /sorter status and alerts
		for (Map.Entry<Slot, List<Pos>> e : groups.entrySet()) {
			int total = 0, used = 0;
			for (Pos p : e.getValue()) {
				Inventory in = inv(p);
				if (in == null) continue;
				for (ItemStack s : in.getStorageContents()) { total++; if (s != null && !s.getType().isAir()) used++; }
			}
			usage.put(e.getKey().label() + " (" + e.getValue().size() + " chests)", total == 0 ? 0 : (used * 100 / total));
			if (total > 0 && used * 100 / total >= 95 && !claimableExists) {
				plugin.alert("full:" + name + ":" + e.getKey().label(), "[" + name + "] The '" + e.getKey().label()
					+ "' chests are almost full and there are no empty chests to claim.");
			}
		}

		if (plugin.getConfig().getBoolean("merge-stacks", true)) planCompaction(groups);

		// rotate through slot chests for tidying (merge + sort inside the chest)
		if (plugin.getConfig().getBoolean("sort-within-chest", true)) {
			List<Pos> slotChests = new ArrayList<>();
			for (Pos p : containers) if (role(p).kind() == Kind.SLOT) slotChests.add(p);
			for (int i = 0; i < Math.min(8, slotChests.size()); i++) {
				tidyQueue.add(slotChests.get(tidyCursor % slotChests.size()));
				tidyCursor++;
			}
		}

		if (!plugin.watches().isEmpty()) {
			Map<Material, Integer> t = totals();
			for (Map.Entry<Material, Integer> e : plugin.watches().entrySet()) {
				int have = t.getOrDefault(e.getKey(), 0);
				if (have < e.getValue()) {
					plugin.alert("low:" + name + ":" + e.getKey(), "[" + name + "] Low stock: "
						+ e.getKey().name().toLowerCase() + " is down to " + have + " (below " + e.getValue() + ").");
				}
			}
		}

		evaluateRules();
		evaluateAutoCraft();

		long now = System.currentTimeMillis();
		blacklist.values().removeIf(t -> t < now);
		ignoreItems.values().removeIf(t -> t < now);
	}

	private record Part(Pos p, int amt) {}

	private void planCompaction(Map<Slot, List<Pos>> groups) {
		for (List<Pos> chests : groups.values()) {
			if (chests.size() < 2) continue;
			Map<Material, List<Part>> partials = new HashMap<>();
			for (Pos p : chests) {
				Inventory in = inv(p);
				if (in == null) continue;
				for (ItemStack s : in.getStorageContents()) {
					if (s == null || s.getType().isAir() || s.getAmount() >= s.getMaxStackSize()) continue;
					if (plugin.neverMove().contains(s.getType())) continue;
					partials.computeIfAbsent(s.getType(), k -> new ArrayList<>()).add(new Part(p, s.getAmount()));
				}
			}
			for (Map.Entry<Material, List<Part>> e : partials.entrySet()) {
				List<Part> parts = e.getValue();
				Set<Pos> distinct = new HashSet<>();
				for (Part pt : parts) distinct.add(pt.p());
				if (distinct.size() < 2) continue;
				parts.sort(Comparator.comparingInt(Part::amt));
				Part donor = parts.get(0);
				Part target = null;
				for (int i = parts.size() - 1; i >= 0; i--) {
					if (!parts.get(i).p().equals(donor.p())) { target = parts.get(i); break; }
				}
				if (target != null && !compact.containsKey(donor.p())) {
					compact.put(donor.p(), new Compact(e.getKey(), target.p()));
					work.add(donor.p());
				}
			}
		}
	}

	/** Merges partial stacks and sorts the contents of one chest, only writing if something changed. */
	private void tidy(Pos p) {
		Inventory in = inv(p);
		if (in == null || !in.getViewers().isEmpty()) return;
		ItemStack[] cur = in.getStorageContents();
		List<ItemStack> list = new ArrayList<>();
		for (ItemStack s : cur) {
			if (s == null || s.getType().isAir()) continue;
			ItemStack c = s.clone();
			for (ItemStack e : list) {
				if (e.isSimilar(c) && e.getAmount() < e.getMaxStackSize()) {
					int move = Math.min(c.getAmount(), e.getMaxStackSize() - e.getAmount());
					e.setAmount(e.getAmount() + move);
					c.setAmount(c.getAmount() - move);
					if (c.getAmount() <= 0) break;
				}
			}
			if (c.getAmount() > 0) list.add(c);
		}
		list.sort(Comparator.comparing((ItemStack s) -> Variants.sortKey(s)).thenComparing(s -> -s.getAmount()));
		ItemStack[] out = new ItemStack[cur.length];
		for (int i = 0; i < list.size() && i < out.length; i++) out[i] = list.get(i);
		if (!Arrays.equals(cur, out)) in.setStorageContents(out);
	}

	// ---------------------------------------------------------------- golems

	List<CopperGolem> golems() {
		World w = world();
		List<CopperGolem> out = new ArrayList<>();
		if (w == null) return out;
		for (CopperGolem g : w.getEntitiesByClass(CopperGolem.class)) {
			if (g.isValid() && inRoom(g.getLocation())) out.add(g);
		}
		out.sort(Comparator.comparing(CopperGolem::getUniqueId));
		return out;
	}

	void tick(int interval) {
		clock += interval;
		World w = world();
		if (w == null || !hasRoom() || plugin.paused()) return;
		if (clock >= nextScan) {
			refresh();
			nextScan = clock + Math.max(20, plugin.getConfig().getInt("scan-interval-ticks", 100));
		}

		List<CopperGolem> all = golems();
		manageAutoGolems(all);
		int max = Math.max(1, plugin.getConfig().getInt("max-golems", 4));
		List<CopperGolem> active = all.size() > max ? all.subList(0, max) : all;
		List<CopperGolem> activeAll = new ArrayList<>(active);
		Set<UUID> keepIds = new HashSet<>();
		for (Map.Entry<UUID, Worker> we : workers.entrySet()) {
			if (!we.getValue().trip) continue;
			boolean present = false;
			for (CopperGolem g0 : activeAll) if (g0.getUniqueId().equals(we.getKey())) { present = true; break; }
			if (present) continue;
			Entity en = plugin.getServer().getEntity(we.getKey());
			if (en instanceof CopperGolem cg && cg.isValid()) activeAll.add(cg); else keepIds.add(we.getKey());
		}
		active = activeAll;

		Fetch waiting = fetches.peekFirst();
		if (waiting != null && !waiting.warned && System.currentTimeMillis() - waiting.created > 45_000) {
			waiting.warned = true;
			Player wp = playerOf(waiting);
			if (wp != null) wp.sendMessage(golems().isEmpty()
				? "[CopperSorter] There are no copper golems inside this room, so your request is waiting."
				: "[CopperSorter] All golems are carrying items right now - yours is next.");
		}

		Set<UUID> ids = new HashSet<>();
		for (CopperGolem g : active) ids.add(g.getUniqueId());
		for (Iterator<Map.Entry<UUID, Worker>> it = workers.entrySet().iterator(); it.hasNext(); ) {
			Map.Entry<UUID, Worker> e = it.next();
			if (!ids.contains(e.getKey()) && !keepIds.contains(e.getKey())) { releaseAll(e.getValue(), null); it.remove(); }
		}

		preemptIfNeeded(active);

		boolean nc = plugin.getConfig().getBoolean("golems-no-collide", true);
		for (CopperGolem g : active) {
			try {
				if (nc && noCollide.add(g.getUniqueId())) g.setCollidable(false);
				else if (!nc && noCollide.remove(g.getUniqueId())) g.setCollidable(true);
			} catch (Throwable ignored) { }
		}

		List<Item> dropped = null;
		if (plugin.getConfig().getBoolean("collect-dropped-items", true)) {
			dropped = new ArrayList<>();
			long now = System.currentTimeMillis();
			for (Item it : w.getEntitiesByClass(Item.class)) {
				if (!it.isValid() || it.getTicksLived() < 40 || !inRoom(it.getLocation())) continue;
				if (claimedItems.contains(it.getUniqueId())) continue;
				Long ig = ignoreItems.get(it.getUniqueId());
				if (ig != null && ig > now) continue;
				if (plugin.neverMove().contains(it.getItemStack().getType())) continue;
				dropped.add(it);
			}
		}

		for (CopperGolem g : active) {
			Worker wk = workers.computeIfAbsent(g.getUniqueId(), k -> new Worker());
			wk.last = g.getLocation();
			try {
				step(wk, g, dropped, interval);
			} catch (Throwable t) {
				plugin.getLogger().warning("Golem step error: " + t);
				releaseAll(wk, g);
				wk.st = St.IDLE;
			}
		}

		for (int i = 0; i < 3 && !tidyQueue.isEmpty(); i++) {
			Pos p = tidyQueue.iterator().next();
			tidyQueue.remove(p);
			try { tidy(p); } catch (Throwable ignored) { }
		}
	}

	private void manageAutoGolems(List<CopperGolem> all) {
		if (!plugin.getConfig().getBoolean("auto-golems", false)) return;
		World w = world();
		int backlog = work.size() + fetches.size();
		if (backlog > 0) lastBacklog = clock;
		int max = Math.max(1, plugin.getConfig().getInt("max-golems", 4));
		int threshold = plugin.getConfig().getInt("auto-golem-threshold", 15);
		if (backlog >= threshold && all.size() < max && home != null && clock >= nextSpawn) {
			CopperGolem g = w.spawn(home.center(w).add(0, -0.5, 0), CopperGolem.class);
			g.addScoreboardTag("coppersorter_auto");
			nextSpawn = clock + 200;
			return;
		}
		long despawn = plugin.getConfig().getLong("auto-golem-despawn-seconds", 90) * 20L;
		if (backlog == 0 && clock - lastBacklog >= despawn) {
			for (CopperGolem g : all) {
				if (!g.getScoreboardTags().contains("coppersorter_auto")) continue;
				Worker wk = workers.get(g.getUniqueId());
				if (wk != null && (wk.st != St.IDLE || wk.carried != null)) continue;
				workers.remove(g.getUniqueId());
				g.remove();
				break;
			}
		}
	}

	private long timeoutTicks() { return plugin.getConfig().getLong("task-timeout-seconds", 30) * 20L; }

	private void step(Worker wk, CopperGolem g, List<Item> dropped, int interval) {
		if (wk.trip) {
			if (wk.st == St.IDLE) {
				if (inRoom(g.getLocation())) endTrip(wk, g);
				else {
					// a trip ended outside the room (failed or cancelled): walk back before the protection is lifted
					wk.st = St.TO_HOME;
					wk.deadline = clock + timeoutTicks() * 3;
					wk.pathFails = 0; wk.sinceMove = 99; wk.rescues = 0; wk.stillTicks = 0; wk.lastLoc = null; wk.plan = null; wk.planned = false;
				}
			}
			if (wk.trip) tripProtect(wk, g);
		}
		switch (wk.st) {
			case IDLE -> {
				if (wk.anim > 0 && --wk.anim == 0) setState(g, CopperGolem.State.IDLE);
				if (!beginJob(wk, g, dropped)) goHomeIfIdle(wk, g, interval);
			}
			case TO_SOURCE -> {
				if (!isStorage(wk.source)) { failSource(wk, false); return; }
				if (near(g, wk.source.center(g.getWorld()))) pickup(wk, g);
				else {
					Location st = standOrNull(g, wk.source);
					travel(wk, g, st != null ? st : wk.source.center(g.getWorld()), true, st);
				}
			}
			case TO_DEST -> {
				if (!isStorage(wk.dest)) { retarget(wk, g); return; }
				if (near(g, wk.dest.center(g.getWorld()))) deposit(wk, g);
				else {
					Location st = standOrNull(g, wk.dest);
					travel(wk, g, st != null ? st : wk.dest.center(g.getWorld()), false, st);
				}
			}
			case TO_ITEM -> {
				Entity e = plugin.getServer().getEntity(wk.itemId);
				if (!(e instanceof Item it) || !it.isValid()) { claimedItems.remove(wk.itemId); wk.st = St.IDLE; return; }
				if (g.getLocation().distanceSquared(it.getLocation()) <= 2.0 * 2.0) pickupItem(wk, g, it);
				else if (clock > wk.deadline) { claimedItems.remove(wk.itemId); ignoreItems.put(wk.itemId, System.currentTimeMillis() + 60_000); wk.st = St.IDLE; }
				else travel(wk, g, it.getLocation(), null, null);
			}
			case TO_HOME -> {
				if (inRoom(g.getLocation())) { wk.st = St.IDLE; return; }
				Location ht = homeTarget(g);
				if (ht == null) { wk.st = St.IDLE; return; }
				travel(wk, g, ht, null, ht);
			}
			case TO_TABLE -> {
				if (!isCraftTable() || near(g, craftTable.center(g.getWorld()))) { doCraft(wk, g); return; }
				Location st = standOrNull(g, craftTable);
				travel(wk, g, st != null ? st : craftTable.center(g.getWorld()), null, st);
			}
			case TO_OUTPUT -> {
				if (wk.outDest == null || !isStorage(wk.outDest)) {
					Player op = playerOf(wk.fetch);
					if (op != null) op.sendMessage("[CopperSorter] The destination is gone, so the items went back to storage.");
					returnCarried(wk, g); wk.fetch = null; wk.st = St.IDLE; return;
				}
				if (near(g, wk.outDest.center(g.getWorld()))) deliverToOutput(wk, g);
				else {
					Location st = standOrNull(g, wk.outDest);
					travel(wk, g, st != null ? st : wk.outDest.center(g.getWorld()), null, st);
				}
			}
			case TO_PLAYER -> {
				Player pl = playerOf(wk.fetch);
				if (pl == null || !pl.isOnline() || !pl.getWorld().equals(g.getWorld())) {
					returnCarried(wk, g); wk.fetch = null; wk.st = St.IDLE; return;
				}
				double fr = plugin.getConfig().getDouble("fetch-reach", 3.5);
				if (g.getLocation().distanceSquared(pl.getLocation()) <= fr * fr) { deliver(wk, g, pl, false); return; }
				if (clock > wk.deadline || wk.pathFails >= 3) {
					if (plugin.getConfig().getString("fetch-fallback", "deliver").equalsIgnoreCase("deliver")) {
						deliver(wk, g, pl, true);
					} else {
						pl.sendMessage("[CopperSorter] The golem couldn't reach you, so the items went back to storage.");
						returnCarried(wk, g); wk.fetch = null; wk.st = St.IDLE;
					}
					return;
				}
				Pathfinder pf = g.getPathfinder();
				wk.sinceMove++;
				if (pf.hasPath() && wk.sinceMove < 4) return;
				wk.sinceMove = 0;
				Pos feet = new Pos(pl.getLocation().getBlockX(), pl.getLocation().getBlockY(), pl.getLocation().getBlockZ());
				if (!pf.moveTo(standLocation(g, feet), plugin.getConfig().getDouble("walk-speed", 1.0))) wk.pathFails++;
			}
		}
	}

	/** Where a golem that ended up outside the room should walk back to. */
	private Location homeTarget(CopperGolem g) {
		World w = g.getWorld();
		if (home != null) return new Location(w, home.x() + 0.5, home.y(), home.z() + 0.5);
		Pos best = null;
		double bd = Double.MAX_VALUE;
		for (Pos p : containers) {
			double d = g.getLocation().distanceSquared(p.center(w));
			if (d < bd) { bd = d; best = p; }
		}
		if (best == null) return null;
		Location st = standOrNull(g, best);
		return st != null ? st : best.center(w);
	}

	private boolean near(CopperGolem g, Location target) {
		double r = plugin.getConfig().getDouble("reach", 2.5);
		return g.getLocation().getWorld() != null && g.getLocation().distanceSquared(target) <= r * r;
	}

	private void goHomeIfIdle(Worker wk, CopperGolem g, int interval) {
		wk.idleTicks += interval;
		if (home == null) return;
		long after = plugin.getConfig().getLong("home-idle-seconds", 8) * 20L;
		if (wk.idleTicks < after) return;
		int hh = g.getUniqueId().hashCode();
		double ox = ((hh & 7) - 3) * 0.6, oz = (((hh >> 3) & 7) - 3) * 0.6;   // each golem waits at its own spot near home
		Location h = new Location(g.getWorld(), home.x() + 0.5 + ox, home.y(), home.z() + 0.5 + oz);
		if (g.getLocation().distanceSquared(h) > 4 * 4 && !g.getPathfinder().hasPath()) {
			g.getPathfinder().moveTo(h, plugin.getConfig().getDouble("walk-speed", 1.0));
		}
	}

	// ---------------------------------------------------------------- job selection

	private boolean beginJob(Worker wk, CopperGolem g, List<Item> dropped) {
		Location gl = g.getLocation();
		wk.fetch = null; wk.compactJob = null; wk.itemId = null; wk.extras.clear();

		// 1) fetch requests: players, restock / surplus chests and furnace feeding
		for (Iterator<Fetch> it = fetches.iterator(); it.hasNext(); ) {
			Fetch f = it.next();
			Pos src = findFetchSource(f, gl);
			if (src != null) { it.remove(); return start(wk, Job.FETCH, src, f, null); }
			if (f.player != null && f.template == null && !f.waitingRemote && canPull(f.mat) && !existsInStorage(f.mat)) {
				f.waitingRemote = true;
				requestPull(f.mat, f.remaining, true);
				Player wp = playerOf(f);
				if (wp != null) wp.sendMessage("[CopperSorter] Not in storage - a golem is fetching it from an outpost first.");
				continue;
			}
			if (f.waitingRemote && hasPull(f.mat)) continue;
			boolean stillThere = existsFor(f);
			if (stillThere && System.currentTimeMillis() - f.created < 240_000L) continue;   // busy or unreachable right now: keep waiting
			it.remove();
			Player np = playerOf(f);
			if (np != null) np.sendMessage(stillThere
				? "[CopperSorter] The golems couldn't reach the chests holding " + fname(f) + " in time. Try again."
				: "[CopperSorter] No more " + fname(f) + " in storage.");
		}

		// 1a) trips to outposts that a player asked for
		PullReq manualPull = nextPull(true);
		if (manualPull != null && startPull(wk, g, manualPull)) return true;

		// 1b) crafts a player asked for
		CraftReq manual = nextCraft(true);
		if (manual != null) return startCraft(wk, g, manual);

		// 2) messy chests (priority-tagged first), then 3) misfiled / compaction
		Pos best = null;
		double bk = Double.MAX_VALUE;
		for (Pos p : work) {
			if (claimedSources.contains(p) || blacklisted(p)) continue;
			Kind k = role(p).kind();
			if (k != Kind.NORMAL && k != Kind.INPUT) continue;
			double key = (urgent.contains(p) ? 0 : hasPriorityTag(p) ? 500_000.0 : 1_000_000.0) + score(p, gl, wk);
			if (key < bk) { bk = key; best = p; }
		}
		if (best != null) return start(wk, Job.SORT, best, null, null);

		// dropped items on the floor
		if (dropped != null) {
			Item bi = null;
			double bd = Double.MAX_VALUE;
			for (Item it : dropped) {
				if (claimedItems.contains(it.getUniqueId())) continue;
				double d = gl.distanceSquared(it.getLocation());
				if (d < bd) { bd = d; bi = it; }
			}
			if (bi != null) {
				claimedItems.add(bi.getUniqueId());
				wk.itemId = bi.getUniqueId();
				wk.job = Job.DROPPED;
				wk.st = St.TO_ITEM;
				wk.deadline = clock + timeoutTicks();
				wk.pathFails = 0; wk.sinceMove = 99; wk.rescues = 0; wk.stillTicks = 0; wk.lastLoc = null; wk.plan = null; wk.planned = false; wk.idleTicks = 0;
				return true;
			}
		}

		// collect smelted items from furnaces
		Pos furn = null;
		double fdist = Double.MAX_VALUE;
		for (Pos p : collectNeeded) {
			if (claimedSources.contains(p)) continue;
			double d = gl.distanceSquared(p.center(gl.getWorld()));
			if (d < fdist) { fdist = d; furn = p; }
		}
		if (furn != null) return start(wk, Job.COLLECT, furn, null, null);

		// automatic outpost pulls (restock rules)
		PullReq autoPull = nextPull(false);
		if (autoPull != null && startPull(wk, g, autoPull)) return true;

		// automatic stock-keeping crafts
		CraftReq auto = nextCraft(false);
		if (auto != null) return startCraft(wk, g, auto);

		best = null; bk = Double.MAX_VALUE;
		for (Pos p : work) {
			if (claimedSources.contains(p) || blacklisted(p) || role(p).kind() != Kind.SLOT) continue;
			double d = score(p, gl, wk);
			if (d < bk) { bk = d; best = p; }
		}
		if (best != null) {
			Compact cj = compact.get(best);
			return start(wk, cj != null && !hasMisplacedNow(best) ? Job.COMPACT : Job.MISPLACED, best, null, cj);
		}
		return false;
	}

	/** Lower is better: close by, but chests that have waited long win, and floors that already have a golem lose a little. */
	private double score(Pos p, Location gl, Worker self) {
		World w = gl.getWorld();
		double dist = Math.sqrt(gl.distanceSquared(p.center(w)));
		long now = System.currentTimeMillis();
		double age = Math.min(90.0, (now - firstSeen.getOrDefault(p, now)) / 1000.0);
		double crowd = 0;
		for (Worker o : workers.values()) {
			if (o == self) continue;
			Pos t = o.source != null ? o.source : o.dest != null ? o.dest : o.outDest;
			if (t != null && Math.abs(t.y() - p.y()) <= 3) crowd += 15;
		}
		return dist - age + crowd;
	}

	private boolean hasMisplacedNow(Pos p) {
		Inventory in = inv(p);
		Role r = role(p);
		return in != null && r.kind() == Kind.SLOT && hasMisplaced(in, r.slot());
	}

	private boolean start(Worker wk, Job job, Pos src, Fetch f, Compact cj) {
		wk.job = job;
		wk.source = src;
		wk.fetch = f;
		wk.compactJob = cj;
		claimedSources.add(src);
		wk.st = St.TO_SOURCE;
		wk.deadline = clock + timeoutTicks();
		wk.pathFails = 0; wk.sinceMove = 99; wk.rescues = 0; wk.stillTicks = 0; wk.lastLoc = null; wk.plan = null; wk.planned = false; wk.idleTicks = 0;
		return true;
	}

	// ---------------------------------------------------------------- pickup / deposit

	private void pickup(Worker wk, CopperGolem g) {
		if (wk.job == Job.COLLECT) { pickupCollect(wk, g); return; }
		Inventory in = inv(wk.source);
		int slot = -1;
		int take = 0;
		if (in != null && wk.job != Job.FETCH && wk.job != Job.COMPACT
			&& plugin.getConfig().getBoolean("unpack-shulkers", true)) unpackShulkers(in);
		if (in != null) {
			ItemStack[] c = in.getStorageContents();
			Role r = role(wk.source);
			for (int i = 0; i < c.length; i++) {
				ItemStack s = c[i];
				if (s == null || s.getType().isAir()) continue;
				boolean ok = switch (wk.job) {
					case SORT -> !plugin.neverMove().contains(s.getType());
					case MISPLACED -> !plugin.neverMove().contains(s.getType())
						&& r.kind() == Kind.SLOT && (isMisplaced(s, r.slot()) || drain.contains(wk.source));
					case COMPACT -> wk.compactJob != null && s.getType() == wk.compactJob.mat()
						&& s.getAmount() < s.getMaxStackSize();
					case FETCH -> s.getType() == wk.fetch.mat && (wk.fetch.template == null || Variants.matches(s, wk.fetch.template));
					case REMOTE -> wk.pull != null && s.getType() == wk.pull.mat && remoteAllowed(wk) > 0;
					default -> false;
				};
				if (ok) { slot = i; break; }
			}
			if (slot >= 0) {
				ItemStack s = in.getItem(slot);
				take = s.getAmount();
				if (wk.job == Job.FETCH) take = Math.min(take, wk.fetch.remaining);
				if (wk.job == Job.REMOTE) take = Math.min(take, Math.min(wk.pull.remaining, remoteAllowed(wk)));
				ItemStack taken = s.clone();
				taken.setAmount(take);
				if (take >= s.getAmount()) in.setItem(slot, null);
				else { s.setAmount(s.getAmount() - take); in.setItem(slot, s); }
				wk.carried = taken;
			}
		}
		claimedSources.remove(wk.source);
		if (slot < 0 || wk.carried == null) {
			if (wk.job == Job.REMOTE) {
				outpostBlacklist.put(wk.source, System.currentTimeMillis() + 300_000L);
				if (wk.pull != null) pullQueue.addFirst(wk.pull);
				wk.pull = null;
			}
			work.remove(wk.source);
			if (wk.job == Job.FETCH && wk.fetch != null) fetches.addFirst(wk.fetch);
			wk.source = null;
			wk.st = St.IDLE;
			return;
		}

		setHand(g, wk.carried);
		setState(g, CopperGolem.State.GETTING_ITEM);
		wk.anim = 3;
		effect(g.getLocation(), plugin.categoryOf(wk.carried), true);

		if (wk.job == Job.FETCH) {
			Pos od = wk.fetch.chest != null ? wk.fetch.chest
				: (output != null && plugin.getConfig().getBoolean("fetch-to-output", true) && isStorage(output) ? output : null);
			boolean toOutput = od != null;
			wk.outDest = od;
			Player fp = playerOf(wk.fetch);
			if (fp != null) fp.sendMessage("[CopperSorter] A golem picked up " + take + "x " + fname(wk.fetch)
				+ (toOutput ? " and is taking it to the output chest at " + od.str() + "." : " and is bringing it to you."));
			wk.fetch.remaining -= take;
			wk.st = toOutput ? St.TO_OUTPUT : St.TO_PLAYER;
			wk.deadline = clock + timeoutTicks();
			wk.pathFails = 0; wk.sinceMove = 99; wk.rescues = 0; wk.stillTicks = 0; wk.lastLoc = null; wk.plan = null; wk.planned = false;
			return;
		}
		if (wk.job == Job.REMOTE && wk.pull != null) {
			wk.pull.remaining -= take;
			if (wk.pull.remaining > 0) pullQueue.addFirst(wk.pull);
			wk.pull = null;
		}
		if (wk.job == Job.COMPACT && wk.compactJob != null && isStorage(wk.compactJob.target())) {
			wk.dest = wk.compactJob.target();
			Inventory ti = inv(wk.dest);
			if (ti != null && hasSpace(ti, wk.carried)) {
				wk.st = St.TO_DEST;
				wk.deadline = clock + timeoutTicks();
				wk.pathFails = 0; wk.sinceMove = 99; wk.rescues = 0; wk.stillTicks = 0; wk.lastLoc = null; wk.plan = null; wk.planned = false;
				return;
			}
		}
		if (!chooseDest(wk, g)) { giveBack(wk, g); return; }
		collectExtras(wk, g, in);
	}

	/** Grabs more stacks from the same chest that are headed for the same destination chest. */
	private void collectExtras(Worker wk, CopperGolem g, Inventory in) {
		int cap = plugin.getConfig().getInt("carry-stacks", 3);
		if (cap <= 1 || in == null || wk.st != St.TO_DEST || wk.dest == null) return;
		if (wk.job != Job.SORT && wk.job != Job.MISPLACED) return;
		Role r = role(wk.source);
		ItemStack[] c = in.getStorageContents();
		for (int i = 0; i < c.length && wk.extras.size() < cap - 1; i++) {
			ItemStack s = c[i];
			if (s == null || s.getType().isAir() || plugin.neverMove().contains(s.getType())) continue;
			if (wk.job == Job.MISPLACED && !(r.kind() == Kind.SLOT && (isMisplaced(s, r.slot()) || drain.contains(wk.source)))) continue;
			Pos d2 = peekDest(s, g.getLocation());
			if (d2 == null || !d2.equals(wk.dest)) continue;
			in.setItem(i, null);
			wk.extras.add(s);
		}
	}

	private Pos peekDest(ItemStack stack, Location from) {
		for (Slot sl : chain(stack)) {
			Pos p = findIn(sl, stack, from, false);
			if (p != null) return p;
		}
		return null;
	}

	private void unpackShulkers(Inventory in) {
		ItemStack[] c = in.getStorageContents();
		for (int i = 0; i < c.length; i++) {
			ItemStack s = c[i];
			if (s == null || !s.getType().name().endsWith("SHULKER_BOX")) continue;
			if (!(s.getItemMeta() instanceof BlockStateMeta meta) || !(meta.getBlockState() instanceof ShulkerBox sb)) continue;
			Inventory si = sb.getInventory();
			boolean changed = false;
			for (int j = 0; j < si.getSize(); j++) {
				ItemStack inner = si.getItem(j);
				if (inner == null || inner.getType().isAir()) continue;
				Map<Integer, ItemStack> left = in.addItem(inner.clone());
				if (left.isEmpty()) { si.setItem(j, null); changed = true; }
				else {
					ItemStack rest = left.values().iterator().next();
					if (rest.getAmount() != inner.getAmount()) { si.setItem(j, rest); changed = true; }
					break;
				}
			}
			if (changed) { meta.setBlockState(sb); s.setItemMeta(meta); in.setItem(i, s); }
		}
	}

	private boolean hasFilledShulker(Inventory in) {
		for (ItemStack s : in.getStorageContents()) {
			if (s == null || !s.getType().name().endsWith("SHULKER_BOX")) continue;
			if (s.getItemMeta() instanceof BlockStateMeta meta && meta.getBlockState() instanceof ShulkerBox sb) {
				for (ItemStack inner : sb.getInventory().getStorageContents()) if (inner != null && !inner.getType().isAir()) return true;
			}
		}
		return false;
	}

	private void pickupItem(Worker wk, CopperGolem g, Item it) {
		claimedItems.remove(wk.itemId);
		ItemStack s = it.getItemStack();
		it.remove();
		wk.carried = s;
		wk.source = null;
		setHand(g, s);
		setState(g, CopperGolem.State.GETTING_ITEM);
		wk.anim = 3;
		if (!chooseDest(wk, g)) giveBack(wk, g);
	}

	private boolean chooseDest(Worker wk, CopperGolem g) {
		Pos d = findDest(wk.carried, g.getLocation());
		if (d == null) return false;
		wk.dest = d;
		wk.st = St.TO_DEST;
		wk.deadline = clock + timeoutTicks();
		wk.pathFails = 0; wk.sinceMove = 99; wk.rescues = 0; wk.stillTicks = 0; wk.lastLoc = null; wk.plan = null; wk.planned = false;
		return true;
	}

	private void deposit(Worker wk, CopperGolem g) {
		Inventory in = inv(wk.dest);
		if (in == null) { retarget(wk, g); return; }
		List<ItemStack> all = new ArrayList<>();
		all.add(wk.carried);
		all.addAll(wk.extras);
		wk.extras.clear();
		List<ItemStack> left = new ArrayList<>();
		Slot ds = role(wk.dest).slot();
		String gid = g.getUniqueId().toString().substring(0, 4);
		boolean any = false;
		String firstCat = plugin.categoryOf(all.get(0));
		for (ItemStack s : all) {
			int before = s.getAmount();
			String cat = plugin.categoryOf(s);
			Material mat = s.getType();
			Map<Integer, ItemStack> r = in.addItem(s);
			int moved = r.isEmpty() ? before : before - r.values().iterator().next().getAmount();
			if (!r.isEmpty()) left.add(r.values().iterator().next());
			if (moved > 0) {
				any = true;
				plugin.stats().record(cat, gid, moved);
				plugin.log("golem " + gid + " moved " + moved + "x " + mat.name() + " -> " + (ds != null ? ds.label() : "chest")
					+ " @ " + wk.dest.str() + (wk.source != null ? " (from " + wk.source.str() + ")" : " (from floor)"));
			}
		}
		if (any) {
			tidyQueue.add(wk.dest);
			effect(g.getLocation(), firstCat, false);
		}
		if (left.isEmpty()) {
			wk.carried = null;
			setHand(g, null);
			setState(g, CopperGolem.State.DROPPING_ITEM);
			wk.anim = 3;
			wk.st = St.IDLE;
			wk.source = null; wk.dest = null;
			finishCraftTrip(wk);
		} else {
			wk.carried = left.remove(0);
			wk.extras.addAll(left);
			setHand(g, wk.carried);
			retarget(wk, g);
		}
	}

	private void deliverToOutput(Worker wk, CopperGolem g) {
		Fetch f = wk.fetch;
		Pos dest = wk.outDest;
		Player pl = playerOf(f);
		ItemStack s = wk.carried;
		int before = s.getAmount();
		Material mat = s.getType();
		ItemStack rest;
		if (f.mode != 0) {
			FurnaceInventory fi = furnaceInv(dest);
			if (fi == null) { returnCarried(wk, g); wk.fetch = null; wk.st = St.IDLE; return; }
			rest = putInFurnace(fi, s, f.mode);
		} else {
			Inventory in = fullInv(dest);
			if (in == null) { returnCarried(wk, g); wk.fetch = null; wk.st = St.IDLE; return; }
			Map<Integer, ItemStack> left = in.addItem(s);
			rest = left.isEmpty() ? null : left.values().iterator().next();
		}
		int moved = before - (rest == null ? 0 : rest.getAmount());
		f.delivered += moved;
		if (moved > 0 && f.player != null) plugin.audit(f.playerName + " got " + moved + "x " + mat.name() + " in the chest at " + dest.str());
		effect(g.getLocation(), "misc", false);
		if (rest != null) {
			wk.carried = rest;
			if (pl != null) pl.sendMessage("[CopperSorter] The destination chest is full, the rest went back to storage.");
			returnCarried(wk, g);
			wk.fetch = null;
			wk.outDest = null;
			wk.st = St.IDLE;
			return;
		}
		wk.carried = null;
		setHand(g, null);
		setState(g, CopperGolem.State.DROPPING_ITEM);
		wk.anim = 3;
		wk.st = St.IDLE;
		wk.source = null;
		wk.outDest = null;
		if (f.remaining > 0) fetches.addFirst(f);
		else if (pl != null) pl.sendMessage("[CopperSorter] Done: " + f.delivered + "x " + fname(f)
			+ " are in the chest at " + dest.str() + ".");
		wk.fetch = null;
	}

	private void deliver(Worker wk, CopperGolem g, Player pl, boolean direct) {
		ItemStack s = wk.carried;
		wk.carried = null;
		wk.fetch.delivered += s.getAmount();
		plugin.audit(pl.getName() + " received " + s.getAmount() + "x " + s.getType().name() + (direct ? " (handed over directly)" : " (delivered by golem)"));
		Map<Integer, ItemStack> left = pl.getInventory().addItem(s);
		for (ItemStack r : left.values()) pl.getWorld().dropItemNaturally(pl.getLocation(), r);
		setHand(g, null);
		setState(g, CopperGolem.State.DROPPING_ITEM);
		wk.anim = 3;
		effect(g.getLocation(), "misc", false);
		wk.st = St.IDLE;
		wk.source = null;
		if (wk.fetch.remaining > 0) fetches.addFirst(wk.fetch);
		else pl.sendMessage("[CopperSorter] Delivered " + wk.fetch.delivered + "x " + fname(wk.fetch) + "."
			+ (direct ? " (The golem couldn't walk all the way to you, so it was handed over directly.)" : ""));
		plugin.log("golem delivered " + s.getAmount() + "x " + s.getType().name() + " to " + pl.getName());
		wk.fetch = null;
	}

	private void giveBack(Worker wk, CopperGolem g) {
		Pos src = wk.source;
		returnCarried(wk, g);
		if (src != null) blacklist(src);
		wk.st = St.IDLE;
	}

	private void retarget(Worker wk, CopperGolem g) {
		if (wk.dest != null) blacklist(wk.dest);
		if (wk.carried == null) { wk.st = St.IDLE; return; }
		if (!chooseDest(wk, g)) giveBack(wk, g);
	}

	private void failSource(Worker wk, boolean blacklistIt) {
		if (wk.source != null) {
			claimedSources.remove(wk.source);
			if (blacklistIt) blacklist(wk.source);
		}
		if (wk.job == Job.FETCH && wk.fetch != null) fetches.addFirst(wk.fetch);
		wk.source = null;
		wk.st = St.IDLE;
	}

	private void releaseAll(Worker wk, CopperGolem g) {
		if (wk.itemId != null) claimedItems.remove(wk.itemId);
		if (wk.craft != null) { craftQueue.addFirst(wk.craft); wk.craft = null; }
		returnCarried(wk, g);
		if (wk.job == Job.FETCH && wk.fetch != null && wk.fetch.remaining > 0 && wk.st == St.TO_SOURCE) fetches.addFirst(wk.fetch);
		wk.st = St.IDLE;
	}

	/** Puts a carried stack back in its source chest, or drops it on the ground so nothing is ever lost. */
	void returnCarried(Worker wk, CopperGolem g) {
		if (wk.source != null) claimedSources.remove(wk.source);
		List<ItemStack> all = new ArrayList<>();
		if (wk.carried != null) all.add(wk.carried);
		all.addAll(wk.extras);
		wk.carried = null;
		wk.extras.clear();
		Inventory in = wk.source != null ? inv(wk.source) : null;
		for (ItemStack rest : all) {
			ItemStack r = rest;
			if (in != null) {
				Map<Integer, ItemStack> left = in.addItem(r);
				r = left.isEmpty() ? null : left.values().iterator().next();
			}
			if (r != null) {
				Location l = g != null ? g.getLocation() : wk.last;
				if (l != null && l.getWorld() != null) {
					Item dropped = l.getWorld().dropItemNaturally(l, r);
					ignoreItems.put(dropped.getUniqueId(), System.currentTimeMillis() + 120_000);
				}
			}
		}
		if (g != null) setHand(g, null);
		wk.source = null;
		wk.dest = null;
	}

	void shutdown() {
		for (UUID id : noCollide) {
			Entity en = plugin.getServer().getEntity(id);
			if (en instanceof CopperGolem cg) { try { cg.setCollidable(true); } catch (Throwable ignored) { } }
		}
		noCollide.clear();
		for (Map.Entry<UUID, Worker> e : new ArrayList<>(workers.entrySet())) {
			Worker w = e.getValue();
			Entity en = plugin.getServer().getEntity(e.getKey());
			CopperGolem cg = en instanceof CopperGolem c ? c : null;
			if (w.itemId != null) claimedItems.remove(w.itemId);
			returnCarried(w, cg);
			if (w.trip) endTrip(w, cg);
		}
		workers.clear();
	}

	// ---------------------------------------------------------------- movement

	private void travel(Worker wk, CopperGolem g, Location target, Boolean toSource, Location safe) {
		if (clock > wk.deadline) { abortTravel(wk, g, toSource); return; }
		boolean rescueOn = plugin.getConfig().getBoolean("stuck-rescue", true);
		if (rescueOn) {
			int interval = Math.max(1, plugin.getConfig().getInt("tick-interval", 10));
			Location now = g.getLocation();
			if (wk.lastLoc != null && wk.lastLoc.getWorld() == now.getWorld() && wk.lastLoc.distanceSquared(now) < 0.04) {
				wk.stillTicks += interval;
			} else {
				wk.stillTicks = 0;
				wk.lastLoc = now;
			}
			long limit = plugin.getConfig().getLong("stuck-seconds", 8) * 20L;
			if (wk.stillTicks >= limit && safe != null && wk.rescues < 3) { rescue(wk, g, safe); return; }
		}
		if (!wk.planned) { wk.planned = true; wk.plan = plugin.planRoute(g.getLocation(), target); }
		Location goal = target;
		if (wk.plan != null) {
			Location wp = wk.plan.peekFirst();
			Location gl = g.getLocation();
			while (wp != null && wp.getWorld() == gl.getWorld() && Math.abs(wp.getY() - gl.getY()) < 3
				&& Math.hypot(wp.getX() - gl.getX(), wp.getZ() - gl.getZ()) < 1.6) {
				wk.plan.pollFirst();
				wk.sinceMove = 99;
				wp = wk.plan.peekFirst();
			}
			if (wp != null) goal = wp;
		}
		Pathfinder pf = g.getPathfinder();
		wk.sinceMove++;
		if (pf.hasPath() && wk.sinceMove < 4) return;
		wk.sinceMove = 0;
		boolean ok = pf.moveTo(goal, plugin.getConfig().getDouble("walk-speed", 1.0));
		if (!ok && ++wk.pathFails >= 3) {
			if (plugin.getConfig().getBoolean("teleport-when-no-route", true) && safe != null && wk.rescues < 3) rescue(wk, g, safe);
			else abortTravel(wk, g, toSource);
		}
	}

	/** Teleports a stuck golem (or one that has no walking route, like another floor) next to where it needs to be. */
	private void rescue(Worker wk, CopperGolem g, Location safe) {
		wk.rescues++;
		wk.stillTicks = 0;
		wk.pathFails = 0;
		wk.sinceMove = 99;
		wk.lastLoc = null;
		try { g.teleport(safe); } catch (Throwable ignored) { }
		effect(safe, "misc", true);
	}

	private void abortTravel(Worker wk, CopperGolem g, Boolean toSource) {
		if (toSource == null) {
			if (wk.job == Job.CRAFT && wk.craft != null && wk.carried == null) { doCraft(wk, g); return; }
			if (wk.job == Job.FETCH && wk.fetch != null) {
				Player fp = playerOf(wk.fetch);
				if (fp != null) fp.sendMessage("[CopperSorter] The golem couldn't get there, so the items went back to storage.");
				wk.fetch = null;
			}
			if (wk.carried != null) returnCarried(wk, g);
			wk.st = St.IDLE;
			if (wk.itemId != null) {
				claimedItems.remove(wk.itemId);
				ignoreItems.put(wk.itemId, System.currentTimeMillis() + 60_000);
			}
			return;
		}
		if (toSource) failSource(wk, true);
		else retarget(wk, g);
	}

	/** A walkable spot next to the chest (the golem cannot stand inside the chest itself). */
	private Location standOrNull(CopperGolem g, Pos p) {
		World w = g.getWorld();
		int[][] offs = {{1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, 1, 0}};
		Location gl = g.getLocation();
		Location best = null;
		double bd = Double.MAX_VALUE;
		for (int[] o : offs) {
			Block b = w.getBlockAt(p.x() + o[0], p.y() + o[1], p.z() + o[2]);
			Block below = b.getRelative(0, -1, 0);
			if (!b.isPassable() || below.isPassable()) continue;
			Location l = new Location(w, b.getX() + 0.5, b.getY(), b.getZ() + 0.5);
			double d = gl.distanceSquared(l);
			if (o[1] == 1) d += 1000;
			if (d < bd) { bd = d; best = l; }
		}
		return best;
	}

	private Location standLocation(CopperGolem g, Pos p) {
		Location st = standOrNull(g, p);
		return st != null ? st : p.center(g.getWorld());
	}

	private void setHand(CopperGolem g, ItemStack s) {
		try {
			EntityEquipment eq = g.getEquipment();
			if (s == null) {
				eq.setItemInMainHand(null);
			} else {
				ItemStack one = s.clone();
				one.setAmount(1);
				eq.setItemInMainHand(one);
			}
			eq.setItemInMainHandDropChance(0f);
		} catch (Throwable ignored) { }
	}

	private void setState(CopperGolem g, CopperGolem.State st) {
		try { g.setGolemState(st); } catch (Throwable ignored) { }
	}

	private void effect(Location l, String cat, boolean pickup) {
		if (!plugin.getConfig().getBoolean("effects", true) || l.getWorld() == null) return;
		try {
			int idx = Math.max(0, Categorizer.BUILTIN.indexOf(cat));
			float pitch = 0.6f + (idx % 10) * 0.15f;
			l.getWorld().playSound(l, pickup ? Sound.ENTITY_ITEM_PICKUP : Sound.BLOCK_NOTE_BLOCK_CHIME, 0.5f, pitch);
			l.getWorld().spawnParticle(Particle.HAPPY_VILLAGER, l.clone().add(0, 0.8, 0), pickup ? 2 : 6, 0.2, 0.2, 0.2, 0);
		} catch (Throwable ignored) { }
	}

	// ---------------------------------------------------------------- outposts, trips and rules

	boolean onTrip(UUID id) {
		Worker w = workers.get(id);
		return w != null && w.trip;
	}

	private boolean holds(Inventory in, Fetch f) {
		if (f.template == null) return in.contains(f.mat);
		for (ItemStack s : in.getStorageContents()) if (Variants.matches(s, f.template)) return true;
		return false;
	}

	private boolean existsFor(Fetch f) {
		for (Pos p : containers) {
			if (role(p).kind() == Kind.KEEP) continue;
			Inventory in = inv(p);
			if (in != null && holds(in, f)) return true;
		}
		return false;
	}

	private String fname(Fetch f) {
		return f.template != null ? Variants.describe(f.template) : f.mat.name().toLowerCase().replace('_', ' ');
	}

	private boolean existsInStorage(Material m) {
		for (Pos p : containers) {
			if (role(p).kind() == Kind.KEEP) continue;
			Inventory in = inv(p);
			if (in != null && in.contains(m)) return true;
		}
		return false;
	}

	/** Requests and deposits come first: a golem that is only on its way to sort something drops that and helps. */
	private void preemptIfNeeded(List<CopperGolem> active) {
		boolean needed = !urgent.isEmpty();
		for (Fetch f : fetches) if (f.player != null && !f.waitingRemote) { needed = true; break; }
		for (CraftReq c : craftQueue) if (!c.auto) { needed = true; break; }
		if (!needed) return;
		for (CopperGolem g : active) {
			Worker w = workers.get(g.getUniqueId());
			if (w == null || w.st == St.IDLE) return;   // someone is free and will take it this tick
		}
		for (CopperGolem g : active) {
			Worker w = workers.get(g.getUniqueId());
			if (w == null || w.trip || w.carried != null) continue;
			if (w.source != null && urgent.contains(w.source)) continue;
			boolean low = w.job == Job.SORT || w.job == Job.MISPLACED || w.job == Job.COMPACT || w.job == Job.DROPPED || w.job == Job.COLLECT;
			if (!low) continue;
			if (w.st == St.TO_SOURCE) {
				if (w.source != null) claimedSources.remove(w.source);
				w.source = null;
				w.st = St.IDLE;
				return;
			}
			if (w.st == St.TO_ITEM) {
				if (w.itemId != null) claimedItems.remove(w.itemId);
				w.st = St.IDLE;
				return;
			}
		}
	}

	private Pos findFetchSource(Fetch f, Location gl) {
		Pos src = null;
		double bd = Double.MAX_VALUE;
		for (Pos p : containers) {
			if (claimedSources.contains(p) || blacklisted(p) || role(p).kind() == Kind.KEEP) continue;
			if (f.chest != null && p.equals(f.chest)) continue;
			Inventory in = inv(p);
			if (in == null || !holds(in, f)) continue;
			double d = gl.distanceSquared(p.center(gl.getWorld()));
			if (d < bd) { bd = d; src = p; }
		}
		return src;
	}

	boolean hasFetchFor(Pos chest, Material mat, int mode) {
		for (Fetch f : fetches) if (chest.equals(f.chest) && (mat == null || f.mat == mat) && (mode < 0 || f.mode == mode)) return true;
		for (Worker w : workers.values()) {
			Fetch f = w.fetch;
			if (f != null && chest.equals(f.chest) && (mat == null || f.mat == mat) && (mode < 0 || f.mode == mode)) return true;
		}
		return false;
	}

	private List<Outpost> myOutposts() { return plugin.outpostsOf(name); }

	boolean canPull(Material mat) {
		if (!plugin.getConfig().getBoolean("outpost-trips", true)) return false;
		long now = System.currentTimeMillis();
		for (Outpost o : myOutposts()) {
			if (!o.allowed.isEmpty() && !o.allowed.contains(mat)) continue;
			for (Pos c : o.chests) {
				Long t = outpostBlacklist.get(c);
				if (t == null || t < now) return true;
			}
		}
		return false;
	}

	boolean hasPull(Material m) {
		for (PullReq p : pullQueue) if (p.mat == m) return true;
		for (Worker w : workers.values()) if (w.pull != null && w.pull.mat == m) return true;
		return false;
	}

	void requestPull(Material m, int amount, boolean manual) {
		if (!hasPull(m)) pullQueue.addLast(new PullReq(m, Math.max(1, amount), manual));
	}

	private PullReq nextPull(boolean manualOnly) {
		for (Iterator<PullReq> it = pullQueue.iterator(); it.hasNext(); ) {
			PullReq p = it.next();
			if (manualOnly && !p.manual) continue;
			it.remove();
			return p;
		}
		return null;
	}

	private Outpost outpostOf(Pos chest) {
		for (Outpost o : myOutposts()) if (o.chests.contains(chest)) return o;
		return null;
	}

	/** How many of the wanted item a golem may still take from this outpost chest (respecting the "keep" amount). */
	private int remoteAllowed(Worker wk) {
		Inventory in = inv(wk.source);
		if (in == null || wk.pull == null) return 0;
		int have = 0;
		for (ItemStack s : in.getStorageContents()) if (s != null && s.getType() == wk.pull.mat) have += s.getAmount();
		Outpost o = outpostOf(wk.source);
		int keep = o == null ? 0 : o.keep.getOrDefault(wk.pull.mat, 0);
		return Math.max(0, have - keep);
	}

	private boolean startPull(Worker wk, CopperGolem g, PullReq pr) {
		Pos best = null;
		double bd = Double.MAX_VALUE;
		long now = System.currentTimeMillis();
		Location gl = g.getLocation();
		for (Outpost o : myOutposts()) {
			if (!o.allowed.isEmpty() && !o.allowed.contains(pr.mat)) continue;
			for (Pos c : o.chests) {
				Long t = outpostBlacklist.get(c);
				if ((t != null && t > now) || claimedSources.contains(c)) continue;
				double d = gl.distanceSquared(c.center(gl.getWorld()));
				if (d < bd) { bd = d; best = c; }
			}
		}
		if (best == null) return false;
		wk.job = Job.REMOTE;
		wk.pull = pr;
		wk.source = best;
		claimedSources.add(best);
		wk.st = St.TO_SOURCE;
		wk.deadline = clock + timeoutTicks() + (long) (Math.sqrt(bd) / 2.0 * 20.0);
		wk.pathFails = 0; wk.sinceMove = 99; wk.rescues = 0; wk.stillTicks = 0; wk.lastLoc = null; wk.plan = null; wk.planned = false;
		wk.idleTicks = 0;
		beginTrip(wk, g);
		return true;
	}

	private static long chunkKey(int cx, int cz) { return ((long) cx << 32) ^ (cz & 0xffffffffL); }

	private void beginTrip(Worker wk, CopperGolem g) {
		wk.trip = true;
		try { g.addScoreboardTag("coppersorter_trip"); } catch (Throwable ignored) { }
		tripProtect(wk, g);
	}

	/** While a golem is away from the room: it can't be killed and the chunks around it (and its target) stay loaded. */
	private void tripProtect(Worker wk, CopperGolem g) {
		if (plugin.getConfig().getBoolean("trip-invulnerable", true)) {
			try { if (!g.isInvulnerable()) g.setInvulnerable(true); } catch (Throwable ignored) { }
		}
		World w = world();
		if (w == null || !plugin.getConfig().getBoolean("trip-load-chunks", true)) return;
		int r = Math.max(0, Math.min(3, plugin.getConfig().getInt("trip-chunk-radius", 2)));
		Set<Long> want = new HashSet<>();
		Location gl = g.getLocation();
		addChunks(want, gl.getBlockX() >> 4, gl.getBlockZ() >> 4, r);
		Pos target = wk.st == St.TO_SOURCE ? wk.source : wk.st == St.TO_DEST ? wk.dest : wk.st == St.TO_OUTPUT ? wk.outDest : null;
		if (target != null) addChunks(want, target.x() >> 4, target.z() >> 4, 1);
		for (Iterator<Long> it = wk.tickets.iterator(); it.hasNext(); ) {
			long k = it.next();
			if (!want.contains(k)) { try { w.removePluginChunkTicket((int) (k >> 32), (int) k, plugin); } catch (Throwable ignored) { } it.remove(); }
		}
		for (long k : want) {
			if (wk.tickets.add(k)) { try { w.addPluginChunkTicket((int) (k >> 32), (int) k, plugin); } catch (Throwable ignored) { } }
		}
	}

	private static void addChunks(Set<Long> out, int cx, int cz, int r) {
		for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) out.add(chunkKey(cx + dx, cz + dz));
	}

	private void endTrip(Worker wk, CopperGolem g) {
		wk.trip = false;
		World w = world();
		if (w != null) {
			for (long k : wk.tickets) { try { w.removePluginChunkTicket((int) (k >> 32), (int) k, plugin); } catch (Throwable ignored) { } }
		}
		wk.tickets.clear();
		if (g != null) {
			try { g.setInvulnerable(false); g.removeScoreboardTag("coppersorter_trip"); } catch (Throwable ignored) { }
		}
	}

	private void pickupCollect(Worker wk, CopperGolem g) {
		FurnaceInventory fi = furnaceInv(wk.source);
		ItemStack r = fi == null ? null : fi.getResult();
		claimedSources.remove(wk.source);
		collectNeeded.remove(wk.source);
		if (r == null || r.getType().isAir()) { wk.source = null; wk.st = St.IDLE; return; }
		fi.setResult(null);
		wk.carried = r;
		setHand(g, r);
		setState(g, CopperGolem.State.GETTING_ITEM);
		wk.anim = 3;
		effect(g.getLocation(), plugin.categoryOf(r), true);
		if (!chooseDest(wk, g)) giveBack(wk, g);
	}

	private void evaluateRules() {
		Map<Material, Integer> tot = totals();

		// pull rules: when storage runs low, fetch from outposts
		if (plugin.getConfig().getBoolean("outpost-trips", true)) {
			for (Map.Entry<Material, Integer> e : plugin.pullRules().entrySet()) {
				int have = tot.getOrDefault(e.getKey(), 0);
				if (have < e.getValue() && canPull(e.getKey())) requestPull(e.getKey(), e.getValue() - have, false);
			}
		}

		// restock chests
		for (Map.Entry<Pos, Map<Material, Integer>> rc : restock.entrySet()) {
			Inventory in = fullInv(rc.getKey());
			if (in == null) continue;
			for (Map.Entry<Material, Integer> r : rc.getValue().entrySet()) {
				int have = 0;
				for (ItemStack s : in.getStorageContents()) if (s != null && s.getType() == r.getKey()) have += s.getAmount();
				int need = r.getValue() - have;
				if (need > 0 && tot.getOrDefault(r.getKey(), 0) > 0 && !hasFetchFor(rc.getKey(), r.getKey(), 0))
					fetches.addLast(Fetch.toChest(r.getKey(), need, rc.getKey(), 0));
			}
		}

		// surplus chest
		if (surplusChest != null && fullInv(surplusChest) != null) {
			for (Map.Entry<Material, Integer> e : plugin.surplusLimits().entrySet()) {
				int have = tot.getOrDefault(e.getKey(), 0);
				if (have > e.getValue() && !hasFetchFor(surplusChest, e.getKey(), 0))
					fetches.addLast(Fetch.toChest(e.getKey(), have - e.getValue(), surplusChest, 0));
			}
		}

		Map<Material, Integer> plain = null;

		// compress rules: turn extra items into blocks
		if (plugin.getConfig().getBoolean("compress-enabled", true) && !plugin.compressRules().isEmpty()) {
			plain = plainTotals();
			for (Map.Entry<Material, Integer> e : plugin.compressRules().entrySet()) {
				Compress cp = plugin.compressFor(e.getKey());
				if (cp == null) continue;
				int excess = plain.getOrDefault(e.getKey(), 0) - e.getValue();
				if (excess < cp.per() || hasCraftJob(cp.result())) continue;
				craftQueue.addLast(new CraftReq(cp.result(), (excess / cp.per()) * cp.resultAmount(), null, null, false, true));
			}
		}

		// smelting
		if (plugin.getConfig().getBoolean("smelting", true) && !furnaces.isEmpty()) {
			if (plain == null) plain = plainTotals();
			for (Pos f : furnaces) {
				FurnaceInventory fi = furnaceInv(f);
				if (fi == null) continue;
				ItemStack res = fi.getResult();
				if (res != null && !res.getType().isAir()) collectNeeded.add(f);
				boolean hasInput = fi.getSmelting() != null && !fi.getSmelting().getType().isAir();
				if (!hasInput && hasFetchFor(f, null, 1)) hasInput = true;
				if (!hasInput) {
					for (Map.Entry<Material, Integer> e : plugin.smeltRules().entrySet()) {
						if (plugin.smeltResult(e.getKey()) == null) continue;
						int excess = plain.getOrDefault(e.getKey(), 0) - e.getValue();
						if (excess <= 0) continue;
						fetches.addLast(Fetch.toChest(e.getKey(), Math.min(64, excess), f, 1));
						hasInput = true;
						break;
					}
				}
				boolean noFuel = fi.getFuel() == null || fi.getFuel().getType().isAir();
				if (hasInput && noFuel && !hasFetchFor(f, null, 2)) {
					for (Material fuel : plugin.smeltFuel()) {
						if (plain.getOrDefault(fuel, 0) > 0) { fetches.addLast(Fetch.toChest(fuel, 8, f, 2)); break; }
					}
				}
			}
		}
	}

	// ---------------------------------------------------------------- crafting

	private record Plan(Map<Material, Integer> per, int resultAmount, int maxCrafts) {}

	private boolean isCraftTable() {
		World w = world();
		return craftTable != null && w != null && w.isChunkLoaded(craftTable.x() >> 4, craftTable.z() >> 4)
			&& w.getBlockAt(craftTable.x(), craftTable.y(), craftTable.z()).getType() == Material.CRAFTING_TABLE;
	}

	/** Ingredient counts for crafting: only plain items (no enchants / names) in non-[keep] chests. */
	private Map<Material, Integer> plainTotals() {
		Map<Material, Integer> out = new HashMap<>();
		for (Pos p : containers) {
			if (role(p).kind() == Kind.KEEP) continue;
			Inventory in = inv(p);
			if (in == null) continue;
			for (ItemStack s : in.getStorageContents()) {
				if (s != null && !s.getType().isAir() && !s.hasItemMeta()) out.merge(s.getType(), s.getAmount(), Integer::sum);
			}
		}
		return out;
	}

	private Plan planFor(Material result, Map<Material, Integer> plain) {
		Plan best = null;
		for (Recipe r : plugin.getServer().getRecipesFor(new ItemStack(result))) {
			List<RecipeChoice> choices = new ArrayList<>();
			if (r instanceof ShapedRecipe sr) {
				for (String row : sr.getShape()) for (char ch : row.toCharArray()) {
					RecipeChoice rc = sr.getChoiceMap().get(ch);
					if (rc != null) choices.add(rc);
				}
			} else if (r instanceof ShapelessRecipe sl) {
				choices.addAll(sl.getChoiceList());
			} else continue;
			if (choices.isEmpty()) continue;

			Map<Material, Integer> per = new HashMap<>();
			boolean ok = true;
			for (RecipeChoice rc : choices) {
				if (!(rc instanceof RecipeChoice.MaterialChoice mc)) { ok = false; break; }
				Material pick = null;
				int bestLeft = -1;
				for (Material m : mc.getChoices()) {
					int left = plain.getOrDefault(m, 0) - per.getOrDefault(m, 0);
					if (left > bestLeft) { bestLeft = left; pick = m; }
				}
				if (pick == null || pick == result) { ok = false; break; }
				per.merge(pick, 1, Integer::sum);
			}
			if (!ok) continue;
			for (Material m : per.keySet()) if (m.getCraftingRemainingItem() != null) ok = false;
			if (!ok) continue;

			int max = Integer.MAX_VALUE;
			for (Map.Entry<Material, Integer> e : per.entrySet()) max = Math.min(max, plain.getOrDefault(e.getKey(), 0) / e.getValue());
			if (max < 1) continue;
			Plan pl = new Plan(per, Math.max(1, r.getResult().getAmount()), max);
			if (best == null || pl.maxCrafts() > best.maxCrafts()) best = pl;
		}
		return best;
	}

	private void consume(Material m, int n) {
		for (Pos p : containers) {
			if (n <= 0) return;
			if (role(p).kind() == Kind.KEEP) continue;
			Inventory in = inv(p);
			if (in == null) continue;
			ItemStack[] c = in.getStorageContents();
			for (int i = 0; i < c.length && n > 0; i++) {
				ItemStack s = c[i];
				if (s == null || s.getType() != m || s.hasItemMeta()) continue;
				int take = Math.min(n, s.getAmount());
				if (take >= s.getAmount()) in.setItem(i, null);
				else { s.setAmount(s.getAmount() - take); in.setItem(i, s); }
				n -= take;
			}
		}
	}

	private boolean hasCraftJob(Material m) {
		for (CraftReq c : craftQueue) if (c.mat == m) return true;
		for (Worker w : workers.values()) {
			if (w.craft != null && w.craft.mat == m) return true;
			if (w.craftReq != null && w.craftReq.mat == m && w.craftReq.remaining > 0) return true;
		}
		return false;
	}

	private void evaluateAutoCraft() {
		if (!plugin.getConfig().getBoolean("auto-craft", true) || plugin.autoCraft().isEmpty()) return;
		Map<Material, Integer> tot = totals();
		craftQueue.removeIf(c -> c.auto && tot.getOrDefault(c.mat, 0) >= plugin.autoCraft().getOrDefault(c.mat, Integer.MAX_VALUE));
		Map<Material, Integer> plain = null;
		for (Map.Entry<Material, Integer> e : plugin.autoCraft().entrySet()) {
			Material m = e.getKey();
			int have = tot.getOrDefault(m, 0);
			if (have >= e.getValue() || hasCraftJob(m)) continue;
			if (plain == null) plain = plainTotals();
			Plan plan = planFor(m, plain);
			if (plan == null) continue;
			craftQueue.addLast(new CraftReq(m, e.getValue() - have, null, null, false, true));
		}
	}

	private CraftReq nextCraft(boolean manualOnly) {
		for (Iterator<CraftReq> it = craftQueue.iterator(); it.hasNext(); ) {
			CraftReq c = it.next();
			if (manualOnly && c.auto) continue;
			it.remove();
			return c;
		}
		return null;
	}

	private boolean startCraft(Worker wk, CopperGolem g, CraftReq cr) {
		wk.job = Job.CRAFT;
		wk.craft = cr;
		wk.source = null;
		wk.idleTicks = 0;
		if (isCraftTable()) {
			wk.st = St.TO_TABLE;
			wk.deadline = clock + timeoutTicks();
			wk.pathFails = 0; wk.sinceMove = 99; wk.rescues = 0; wk.stillTicks = 0; wk.lastLoc = null; wk.plan = null; wk.planned = false;
		} else {
			doCraft(wk, g);
		}
		return true;
	}

	private void craftFailed(CraftReq cr, String why) {
		Player pl = cr.player != null ? plugin.getServer().getPlayer(cr.player) : null;
		if (pl != null) pl.sendMessage("[CopperSorter] Couldn't craft " + cr.mat.name().toLowerCase() + ": " + why);
		plugin.log("craft of " + cr.mat.name() + " failed: " + why);
	}

	/** The golem crafts: ingredients leave storage, the result is carried to the right chest like any other item. */
	private void doCraft(Worker wk, CopperGolem g) {
		CraftReq cr = wk.craft;
		wk.craft = null;
		if (cr == null) { wk.st = St.IDLE; return; }
		Plan plan = planFor(cr.mat, plainTotals());
		if (plan == null) { craftFailed(cr, "the ingredients aren't in storage (or there is no usable recipe)."); wk.st = St.IDLE; return; }
		int maxPerTrip = Math.max(1, new ItemStack(cr.mat).getMaxStackSize() / plan.resultAmount());
		int wanted = (int) Math.ceil(cr.remaining / (double) plan.resultAmount());
		int crafts = Math.min(plan.maxCrafts(), Math.min(maxPerTrip, wanted));
		if (crafts < 1) { wk.st = St.IDLE; return; }
		for (Map.Entry<Material, Integer> e : plan.per().entrySet()) consume(e.getKey(), e.getValue() * crafts);
		int made = crafts * plan.resultAmount();
		cr.remaining -= made;
		cr.made += made;
		if (cr.remaining > 0) craftQueue.addFirst(cr);

		ItemStack out = new ItemStack(cr.mat, made);
		wk.carried = out;
		wk.craftReq = cr;
		wk.source = null;
		setHand(g, out);
		setState(g, CopperGolem.State.GETTING_ITEM);
		wk.anim = 3;
		effect(g.getLocation(), "tools", true);
		plugin.log("golem " + g.getUniqueId().toString().substring(0, 4) + " crafted " + made + "x " + cr.mat.name());
		if (!chooseDest(wk, g)) giveBack(wk, g);
	}

	private void finishCraftTrip(Worker wk) {
		CraftReq cr = wk.craftReq;
		wk.craftReq = null;
		if (cr == null || cr.remaining > 0) return;
		Player pl = cr.player != null ? plugin.getServer().getPlayer(cr.player) : null;
		if (pl == null) return;
		String nm = cr.mat.name().toLowerCase().replace('_', ' ');
		if (cr.give) {
			fetches.addLast(new Fetch(pl.getUniqueId(), pl.getName(), cr.mat, cr.made));
			pl.sendMessage("[CopperSorter] Crafted " + cr.made + "x " + nm + ", a golem is bringing it to you.");
		} else {
			pl.sendMessage("[CopperSorter] Crafted " + cr.made + "x " + nm + " and stored it.");
		}
	}

	void requestCraft(Player p, Material mat, int amount, boolean give) {
		Plan plan = planFor(mat, plainTotals());
		if (plan == null) {
			p.sendMessage("[CopperSorter] Can't craft " + mat.name().toLowerCase().replace('_', ' ')
				+ ": no usable crafting recipe, or the ingredients aren't in storage.");
			return;
		}
		int possible = plan.maxCrafts() * plan.resultAmount();
		int amt = Math.min(amount, possible);
		craftQueue.addFirst(new CraftReq(mat, amt, p.getUniqueId(), p.getName(), give, false));
		plugin.audit(p.getName() + " asked golems to craft " + amt + "x " + mat.name());
		p.sendMessage("[CopperSorter] Golems will craft " + amt + "x " + mat.name().toLowerCase().replace('_', ' ')
			+ (amt < amount ? " (all the ingredients in storage allow)" : "")
			+ (give ? " and bring them to you." : " and store them.")
			+ (isCraftTable() ? "" : " (No crafting table set, so they craft on the spot.)"));
	}

	// ---------------------------------------------------------------- deposit window

	/** Items a player puts in the drop-off window land in an input chest; golems then sort them as usual. */
	void deposit(Player p, ItemStack[] items) {
		int total = 0;
		List<ItemStack> back = new ArrayList<>();
		Location from = p.getLocation();
		for (ItemStack it : items) {
			if (it == null || it.getType().isAir()) continue;
			ItemStack s = it;
			int tries = 0;
			while (s != null && tries++ < 6) {
				Pos c = findDepositChest(s, from);
				if (c == null) break;
				Inventory in = inv(c);
				if (in == null) { blacklist(c); continue; }
				int before = s.getAmount();
				Map<Integer, ItemStack> left = in.addItem(s);
				int moved = left.isEmpty() ? before : before - left.values().iterator().next().getAmount();
				total += moved;
				if (moved > 0) {
					work.add(c);
					urgent.add(c);
					plugin.audit(p.getName() + " deposited " + moved + "x " + s.getType().name());
				}
				s = left.isEmpty() ? null : left.values().iterator().next();
			}
			if (s != null) back.add(s);
		}
		for (ItemStack b : back) {
			for (ItemStack r : p.getInventory().addItem(b).values()) p.getWorld().dropItemNaturally(p.getLocation(), r);
		}
		p.sendMessage("[CopperSorter] Dropped off " + total + " item(s). Golems will sort them."
			+ (back.isEmpty() ? "" : " Some items didn't fit anywhere and were returned to you."));
	}

	private Pos findDepositChest(ItemStack s, Location from) {
		for (int pass = 0; pass < 2; pass++) {
			Pos best = null;
			double bd = Double.MAX_VALUE;
			for (Pos p : containers) {
				if (blacklisted(p)) continue;
				Kind k = role(p).kind();
				if (pass == 0 ? k != Kind.INPUT : k != Kind.NORMAL) continue;
				Inventory in = inv(p);
				if (in == null || !hasSpace(in, s)) continue;
				if (pass == 1 && isEmpty(in)) continue;
				double d = from.distanceSquared(p.center(from.getWorld()));
				if (d < bd) { bd = d; best = p; }
			}
			if (best != null) return best;
		}
		// no input chest with space: turn an empty chest into a drop-off input chest
		Pos best = null;
		double bd = Double.MAX_VALUE;
		for (Pos p : containers) {
			if (blacklisted(p) || claimedSources.contains(p) || role(p).kind() != Kind.NORMAL) continue;
			Inventory in = inv(p);
			if (in == null || !isEmpty(in)) continue;
			double d = from.distanceSquared(p.center(from.getWorld()));
			if (d < bd) { bd = d; best = p; }
		}
		if (best != null) {
			inputSet.add(best);
			roleCache.put(best, new Role(Kind.INPUT, null));
			plugin.markDirty();
		}
		return best;
	}

	// ---------------------------------------------------------------- player features

	void requestFetch(Player p, Material mat, int amount) {
		fetches.addLast(new Fetch(p.getUniqueId(), p.getName(), mat, amount));
		plugin.audit(p.getName() + " requested " + amount + "x " + mat.name());
		p.sendMessage("[CopperSorter] A golem will bring up to " + amount + "x " + mat.name().toLowerCase()
			+ " (" + fetches.size() + " request(s) in queue).");
	}

	void requestFetch(Player p, ItemStack template, int amount) {
		ItemStack key = Variants.normalize(template);
		Fetch f = new Fetch(p.getUniqueId(), p.getName(), key.getType(), amount);
		f.template = key;
		fetches.addLast(f);
		plugin.audit(p.getName() + " requested " + amount + "x " + Variants.describe(key));
		p.sendMessage("[CopperSorter] A golem will bring up to " + amount + "x " + Variants.describe(key)
			+ " (" + fetches.size() + " request(s) in queue).");
	}

	/** Every exact version of every item in storage, with how many there are. */
	Map<ItemStack, Integer> variantTotals() {
		Map<ItemStack, Integer> out = new HashMap<>();
		for (Pos p : containers) {
			if (role(p).kind() == Kind.KEEP) continue;
			Inventory in = inv(p);
			if (in == null) continue;
			for (ItemStack s : in.getStorageContents()) {
				if (s != null && !s.getType().isAir()) out.merge(Variants.normalize(s), s.getAmount(), Integer::sum);
			}
		}
		return out;
	}

	List<Found> findVariant(ItemStack key) {
		List<Found> out = new ArrayList<>();
		for (Pos p : containers) {
			if (role(p).kind() == Kind.KEEP) continue;
			Inventory in = inv(p);
			if (in == null) continue;
			int n = 0;
			for (ItemStack s : in.getStorageContents()) if (Variants.matches(s, key)) n += s.getAmount();
			if (n > 0) out.add(new Found(p, n));
		}
		out.sort(Comparator.comparingInt(Found::count).reversed());
		return out;
	}

	/** Totals of every item in this room's storage (never counts [keep] chests). */
	Map<Material, Integer> totals() {
		Map<Material, Integer> out = new HashMap<>();
		for (Pos p : containers) {
			if (role(p).kind() == Kind.KEEP) continue;
			Inventory in = inv(p);
			if (in == null) continue;
			for (ItemStack s : in.getStorageContents()) {
				if (s != null && !s.getType().isAir()) out.merge(s.getType(), s.getAmount(), Integer::sum);
			}
		}
		return out;
	}

	record Found(Pos pos, int count) {}

	List<Found> find(Material mat) {
		List<Found> out = new ArrayList<>();
		for (Pos p : containers) {
			if (role(p).kind() == Kind.KEEP) continue;
			Inventory in = inv(p);
			if (in == null) continue;
			int n = 0;
			for (ItemStack s : in.getStorageContents()) if (s != null && s.getType() == mat) n += s.getAmount();
			if (n > 0) out.add(new Found(p, n));
		}
		out.sort(Comparator.comparingInt(Found::count).reversed());
		return out;
	}

	int adopt() {
		refresh();
		int n = 0;
		for (Pos p : containers) {
			Role r = role(p);
			Inventory in = inv(p);
			if (r.kind() != Kind.NORMAL || in == null || isEmpty(in)) continue;
			Map<String, Integer> tally = new HashMap<>();
			for (ItemStack s : in.getStorageContents()) {
				if (s == null || s.getType().isAir()) continue;
				tally.merge(plugin.categoryOf(s), s.getAmount(), Integer::sum);
			}
			String top = Collections.max(tally.entrySet(), Map.Entry.comparingByValue()).getKey();
			Slot sl = Slot.cat(top);
			assigned.put(p, sl);
			roleCache.put(p, new Role(Kind.SLOT, sl));
			n++;
		}
		plugin.markDirty();
		return n;
	}

	List<String> statusLines() {
		List<String> out = new ArrayList<>();
		out.add("[" + name + "] " + (plugin.paused() ? "PAUSED" : "running") + " | "
			+ (hasRoom() ? c1.str() + " -> " + c2.str() + " (" + worldName + ")" : "corners not set")
			+ (home != null ? " | home " + home.str() : ""));
		int messy = 0, free = 0, slots = 0;
		for (Pos p : containers) {
			Kind k = role(p).kind();
			Inventory in = inv(p);
			if (in == null) continue;
			if (k == Kind.SLOT) slots++;
			if (k == Kind.NORMAL && isEmpty(in)) free++;
		}
		for (Pos p : work) { Kind k = role(p).kind(); if (k == Kind.NORMAL || k == Kind.INPUT) messy++; }
		out.add("chests: " + containers.size() + " | to sort: " + messy + " | other work (misfiled/merge): "
			+ (work.size() - messy) + " | free to claim: " + free + " | assigned chests: " + slots);
		int total = 0, inside = 0;
		World w = world();
		if (w != null) {
			total = w.getEntitiesByClass(CopperGolem.class).size();
			inside = golems().size();
		}
		out.add("golems working: " + workers.size() + " | loaded in world: " + total + " | inside room: " + inside
			+ " | fetch queue: " + fetches.size() + " | craft queue: " + craftQueue.size());
		if (!usage.isEmpty()) {
			StringBuilder sb = new StringBuilder("fullness: ");
			for (Map.Entry<String, Integer> e : usage.entrySet()) sb.append(e.getKey()).append(' ').append(e.getValue()).append("%, ");
			out.add(sb.substring(0, sb.length() - 2));
		}
		return out;
	}

	Set<String> assignmentsSerialized() {
		Set<String> s = new TreeSet<>();
		for (Map.Entry<Pos, Slot> e : assigned.entrySet()) s.add(e.getKey().str() + "|" + e.getValue().serialize());
		return s;
	}
}
