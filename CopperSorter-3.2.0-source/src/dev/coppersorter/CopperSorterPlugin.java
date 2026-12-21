package dev.coppersorter;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.CopperGolem;
import org.bukkit.entity.Entity;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.FurnaceRecipe;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapedRecipe;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.*;

public final class CopperSorterPlugin extends JavaPlugin implements TabExecutor, Listener {

	private static final int CONFIG_VERSION = 6;

	// ---------- state ----------
	private final Map<String, Room> rooms = new LinkedHashMap<>();
	private final Stats stats = new Stats();
	private boolean paused = false;
	private boolean dirty = false;
	private BukkitTask mainTask, maintTask;
	private File dataFile, statsFile, logFile, historyFile;
	private int maintRuns = 0;
	private long lastBackup = 0;

	// ---------- cached settings ----------
	private String mode = "smart", keepTag = "[keep]", inputTag = "[input]", priorityTag = "[first]";
	private boolean fullest = false;
	private final Set<Material> flagged = new HashSet<>();
	private final Set<Material> dedicated = new HashSet<>();
	private final Set<Material> neverMove = new HashSet<>();
	private final Map<Material, String> overrides = new HashMap<>();
	private final Map<Material, String> customMap = new HashMap<>();
	private final List<String> allCategories = new ArrayList<>();
	private final Map<Material, Integer> watches = new TreeMap<>();
	private final Map<Material, Integer> autoCraft = new TreeMap<>();
	private final Map<String, Route> routes = new LinkedHashMap<>();
	private final Map<String, Outpost> outposts = new LinkedHashMap<>();
	private final Map<Material, Integer> pullRules = new TreeMap<>();
	private final Map<Material, Integer> surplusLimits = new TreeMap<>();
	private final Map<Material, Integer> compressRules = new TreeMap<>();
	private final Map<Material, Integer> smeltRules = new TreeMap<>();
	private final List<Material> smeltFuel = new ArrayList<>();
	private final Map<Material, Compress> compressCache = new HashMap<>();
	private final Map<Material, Material> smeltCache = new HashMap<>();
	private boolean recipesIndexed = false;
	private final Map<UUID, String> currentRoute = new HashMap<>();
	private final Set<UUID> routeShow = new HashSet<>();
	private final Map<UUID, Menu> craftPrompts = new HashMap<>();
	private BukkitTask previewTask;
	private static final String STICK_NAME = "CopperSorter Path Stick";
	private File settingsFile;
	private YamlConfiguration overlay = new YamlConfiguration();

	// ---------- log / alerts ----------
	private final Deque<String> recentLog = new ArrayDeque<>();
	private final List<String> pendingLog = new ArrayList<>();
	private final List<String> pendingHistory = new ArrayList<>();
	private final Map<String, Long> alertTimes = new HashMap<>();
	private final SimpleDateFormat timeFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");

	// ---------- accessors used by Room / Categorizer ----------
	String mode() { return mode; }
	String keepTag() { return keepTag; }
	String inputTag() { return inputTag; }
	String priorityTag() { return priorityTag; }
	boolean fullestFirst() { return fullest; }
	Set<Material> flaggedMaterials() { return flagged; }
	Set<Material> dedicated() { return dedicated; }
	Set<Material> neverMove() { return neverMove; }
	List<String> allCategories() { return allCategories; }
	String overrideOf(Material m) { return overrides.get(m); }
	String customCategoryOf(Material m) { return customMap.get(m); }
	boolean paused() { return paused; }
	Map<Material, Integer> watches() { return watches; }
	Map<Material, Integer> autoCraft() { return autoCraft; }
	Map<Material, Integer> pullRules() { return pullRules; }
	Map<Material, Integer> surplusLimits() { return surplusLimits; }
	Map<Material, Integer> compressRules() { return compressRules; }
	Map<Material, Integer> smeltRules() { return smeltRules; }
	List<Material> smeltFuel() { return smeltFuel; }

	List<Outpost> outpostsOf(String room) {
		List<Outpost> out = new ArrayList<>();
		for (Outpost o : outposts.values()) if (o.room.equalsIgnoreCase(room)) out.add(o);
		return out;
	}

	private void indexRecipes() {
		if (recipesIndexed) return;
		recipesIndexed = true;
		for (Iterator<Recipe> it = getServer().recipeIterator(); it.hasNext(); ) {
			Recipe r = it.next();
			if (r instanceof FurnaceRecipe fr) {
				if (fr.getInputChoice() instanceof RecipeChoice.MaterialChoice mc)
					for (Material m : mc.getChoices()) smeltCache.putIfAbsent(m, fr.getResult().getType());
				continue;
			}
			List<RecipeChoice> ch = new ArrayList<>();
			if (r instanceof ShapedRecipe sr) {
				for (String row : sr.getShape()) for (char c : row.toCharArray()) {
					RecipeChoice rc = sr.getChoiceMap().get(c);
					if (rc != null) ch.add(rc);
				}
			} else if (r instanceof ShapelessRecipe sl) ch.addAll(sl.getChoiceList());
			else continue;
			if (ch.size() != 4 && ch.size() != 9) continue;
			Material only = null;
			boolean ok = true;
			for (RecipeChoice rc : ch) {
				if (!(rc instanceof RecipeChoice.MaterialChoice mc) || mc.getChoices().size() != 1) { ok = false; break; }
				Material m = mc.getChoices().get(0);
				if (only == null) only = m; else if (only != m) { ok = false; break; }
			}
			if (!ok || only == null) continue;
			Material res = r.getResult().getType();
			if (res == only || r.getResult().getAmount() != 1) continue;
			Compress prev = compressCache.get(only);
			if (prev == null || ch.size() > prev.per()) compressCache.put(only, new Compress(res, ch.size(), 1));
		}
	}

	Compress compressFor(Material m) { indexRecipes(); return compressCache.get(m); }
	Material smeltResult(Material m) { indexRecipes(); return smeltCache.get(m); }

	/** Picks a marked route that connects the two places, or null to let the golem find its own way. */
	Deque<Location> planRoute(Location from, Location to) {
		if (routes.isEmpty() || from.getWorld() == null || from.getWorld() != to.getWorld()) return null;
		double direct = from.distance(to);
		if (direct < getConfig().getDouble("route-min-distance", 20)) return null;
		double snap = getConfig().getDouble("route-snap", 30);
		List<Pos> bestPts = null;
		double best = Double.MAX_VALUE;
		for (Route r : routes.values()) {
			if (!r.world.equals(from.getWorld().getName()) || r.points.isEmpty()) continue;
			for (int rev = 0; rev < 2; rev++) {
				if (rev == 0 && r.dir == 2) continue;
				if (rev == 1 && r.dir == 1) continue;
				List<Pos> pts = new ArrayList<>(r.points);
				if (rev == 1) Collections.reverse(pts);
				Pos a = pts.get(0), b = pts.get(pts.size() - 1);
				double d1 = Math.sqrt(Math.pow(from.getX() - a.x(), 2) + Math.pow(from.getY() - a.y(), 2) + Math.pow(from.getZ() - a.z(), 2));
				double d2 = Math.sqrt(Math.pow(to.getX() - b.x(), 2) + Math.pow(to.getY() - b.y(), 2) + Math.pow(to.getZ() - b.z(), 2));
				if (d1 > snap || d2 > snap) continue;
				double cost = d1 + r.length() + d2;
				if (cost < best) { best = cost; bestPts = pts; }
			}
		}
		if (bestPts == null || best > direct * 4 + 60) return null;
		Deque<Location> out = new ArrayDeque<>();
		for (Pos p : bestPts) out.add(new Location(from.getWorld(), p.x() + 0.5, p.y(), p.z() + 0.5));
		return out;
	}
	Stats stats() { return stats; }
	void markDirty() { dirty = true; }
	String categoryOf(ItemStack s) { return Categorizer.of(s, this); }

	void log(String msg) {
		String line = "[" + timeFmt.format(new Date()) + "] " + msg;
		recentLog.addLast(line);
		while (recentLog.size() > 300) recentLog.pollFirst();
		if (getConfig().getBoolean("log-moves", true)) pendingLog.add(line);
	}

	/** "Who took what": requests, deliveries and deposits by players. */
	void audit(String msg) {
		pendingHistory.add("[" + timeFmt.format(new Date()) + "] " + msg);
	}

	void alert(String key, String msg) {
		long now = System.currentTimeMillis();
		Long last = alertTimes.get(key);
		if (last != null && now - last < 600_000) return;
		alertTimes.put(key, now);
		getLogger().warning(msg);
		if (!getConfig().getBoolean("alerts", true)) return;
		for (Player p : Bukkit.getOnlinePlayers()) if (p.hasPermission("coppersorter.admin")) p.sendMessage("[CopperSorter] " + msg);
	}

	// ---------------------------------------------------------------- lifecycle

	@Override
	public void onEnable() {
		getDataFolder().mkdirs();
		migrateConfig();
		saveDefaultConfig();
		reloadConfig();
		settingsFile = new File(getDataFolder(), "settings.yml");
		overlay = YamlConfiguration.loadConfiguration(settingsFile);
		applyOverlay();
		dataFile = new File(getDataFolder(), "data.yml");
		statsFile = new File(getDataFolder(), "stats.yml");
		logFile = new File(getDataFolder(), "moves.log");
		historyFile = new File(getDataFolder(), "history.log");
		loadSettings();
		backupData();
		loadData();
		stats.load(statsFile);
		Objects.requireNonNull(getCommand("sorter")).setExecutor(this);
		getServer().getPluginManager().registerEvents(this, this);
		startTasks();
		for (World wd : getServer().getWorlds()) {
			for (CopperGolem cg : wd.getEntitiesByClass(CopperGolem.class)) {
				if (cg.getScoreboardTags().contains("coppersorter_trip")) { cg.setInvulnerable(false); cg.removeScoreboardTag("coppersorter_trip"); }
			}
		}
		getLogger().info("CopperSorter " + getDescription().getVersion() + " enabled with " + rooms.size() + " room(s).");
	}

	@Override
	public void onDisable() {
		for (Player pl : Bukkit.getOnlinePlayers()) {
			if (pl.getOpenInventory().getTopInventory().getHolder() instanceof DepositHolder) pl.closeInventory();
		}
		if (mainTask != null) mainTask.cancel();
		if (maintTask != null) maintTask.cancel();
		if (previewTask != null) previewTask.cancel();
		for (Room r : rooms.values()) r.shutdown();
		flushLog();
		saveData();
		stats.save(statsFile);
	}

	private void migrateConfig() {
		File cfg = new File(getDataFolder(), "config.yml");
		if (!cfg.exists()) return;
		YamlConfiguration y = YamlConfiguration.loadConfiguration(cfg);
		if (y.getInt("config-version", 1) >= CONFIG_VERSION) return;
		try {
			Files.move(cfg.toPath(), new File(getDataFolder(), "config.old.yml").toPath(), StandardCopyOption.REPLACE_EXISTING);
			getLogger().info("Old config saved as config.old.yml, new default config written.");
		} catch (IOException e) {
			getLogger().warning("Could not move old config: " + e);
		}
	}

	private void startTasks() {
		if (mainTask != null) mainTask.cancel();
		if (maintTask != null) maintTask.cancel();
		int interval = Math.max(1, getConfig().getInt("tick-interval", 10));
		mainTask = getServer().getScheduler().runTaskTimer(this, () -> {
			if (paused) return;
			for (Room r : rooms.values()) {
				try { r.tick(interval); } catch (Throwable t) { getLogger().warning("Room tick error: " + t); }
			}
		}, 40L, interval);
		if (previewTask != null) previewTask.cancel();
		previewTask = getServer().getScheduler().runTaskTimer(this, this::showRoutes, 20L, 10L);
		maintTask = getServer().getScheduler().runTaskTimer(this, () -> {
			flushLog();
			if (dirty) { dirty = false; saveData(); }
			if (++maintRuns % 12 == 0) stats.save(statsFile);
			if (System.currentTimeMillis() - lastBackup > getConfig().getLong("backup-interval-minutes", 60) * 60_000L) backupData();
		}, 100L, 100L);
	}

	private void loadSettings() {
		mode = getConfig().getString("sort-mode", "smart").toLowerCase();
		if (!List.of("category", "item", "smart").contains(mode)) mode = "smart";
		keepTag = getConfig().getString("keep-tag", "[keep]").toLowerCase();
		inputTag = getConfig().getString("input-tag", "[input]").toLowerCase();
		priorityTag = getConfig().getString("priority-tag", "[first]").toLowerCase();
		fullest = getConfig().getString("fill-strategy", "nearest").equalsIgnoreCase("fullest");

		readMaterials("flagged-materials", flagged);
		readMaterials("dedicated-materials", dedicated);
		readMaterials("never-move", neverMove);
		smeltFuel.clear();
		for (String f : getConfig().getStringList("smelt-fuel")) { Material fm = Material.matchMaterial(f); if (fm != null) smeltFuel.add(fm); }

		overrides.clear();
		ConfigurationSection ov = getConfig().getConfigurationSection("item-overrides");
		if (ov != null) for (String k : ov.getKeys(false)) {
			Material m = Material.matchMaterial(k);
			if (m != null) overrides.put(m, Objects.requireNonNull(ov.getString(k)).toLowerCase());
			else getLogger().warning("Unknown material in item-overrides: " + k);
		}

		customMap.clear();
		allCategories.clear();
		allCategories.addAll(Categorizer.BUILTIN);
		ConfigurationSection cc = getConfig().getConfigurationSection("custom-categories");
		if (cc != null) for (String cat : cc.getKeys(false)) {
			String c = cat.toLowerCase();
			if (!allCategories.contains(c)) allCategories.add(c);
			for (String mn : cc.getStringList(cat)) {
				Material m = Material.matchMaterial(mn);
				if (m != null) customMap.put(m, c);
				else getLogger().warning("Unknown material in custom category '" + cat + "': " + mn);
			}
		}
	}

	private void readMaterials(String key, Set<Material> into) {
		into.clear();
		for (String s : getConfig().getStringList(key)) {
			Material m = Material.matchMaterial(s);
			if (m == null) getLogger().warning("Unknown material in " + key + ", skipped: " + s);
			else into.add(m);
		}
	}

	// ---------------------------------------------------------------- persistence

	private void loadData() {
		rooms.clear();
		watches.clear();
		autoCraft.clear();
		favorites.clear();
		routes.clear();
		outposts.clear();
		pullRules.clear();
		surplusLimits.clear();
		compressRules.clear();
		smeltRules.clear();
		if (!dataFile.exists()) return;
		YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
		ConfigurationSection ws = y.getConfigurationSection("watch");
		if (ws != null) for (String k : ws.getKeys(false)) {
			Material m = Material.matchMaterial(k);
			if (m != null) watches.put(m, ws.getInt(k));
		}
		readIntMap(y.getConfigurationSection("pull"), pullRules);
		readIntMap(y.getConfigurationSection("surplus-limits"), surplusLimits);
		readIntMap(y.getConfigurationSection("compress"), compressRules);
		readIntMap(y.getConfigurationSection("smelt"), smeltRules);
		ConfigurationSection rts = y.getConfigurationSection("routes");
		if (rts != null) for (String rn : rts.getKeys(false)) {
			ConfigurationSection rs2 = rts.getConfigurationSection(rn);
			if (rs2 == null) continue;
			Route r = new Route(rn, rs2.getString("world", "world"));
			r.dir = rs2.getInt("dir", 0);
			for (String pt : rs2.getStringList("points")) r.points.add(Pos.parse(pt));
			routes.put(rn, r);
		}
		ConfigurationSection ops = y.getConfigurationSection("outposts");
		if (ops != null) for (String on : ops.getKeys(false)) {
			ConfigurationSection os2 = ops.getConfigurationSection(on);
			if (os2 == null) continue;
			Outpost o = new Outpost(on, os2.getString("room", "main"), os2.getString("world", "world"));
			for (String c : os2.getStringList("chests")) o.chests.add(Pos.parse(c));
			for (String m : os2.getStringList("allowed")) { Material mm = Material.matchMaterial(m); if (mm != null) o.allowed.add(mm); }
			ConfigurationSection ks = os2.getConfigurationSection("keep");
			if (ks != null) for (String k : ks.getKeys(false)) { Material mm = Material.matchMaterial(k); if (mm != null) o.keep.put(mm, ks.getInt(k)); }
			outposts.put(on, o);
		}
		ConfigurationSection acs = y.getConfigurationSection("autocraft");
		if (acs != null) for (String k : acs.getKeys(false)) {
			Material m = Material.matchMaterial(k);
			if (m != null) autoCraft.put(m, acs.getInt(k));
		}
		ConfigurationSection fs = y.getConfigurationSection("favorites");
		if (fs != null) for (String u : fs.getKeys(false)) {
			Set<String> set = new LinkedHashSet<>(fs.getStringList(u));
			try { favorites.put(UUID.fromString(u), set); } catch (IllegalArgumentException ignored) { }
		}
		try {
			ConfigurationSection rs = y.getConfigurationSection("rooms");
			if (rs != null) {
				for (String name : rs.getKeys(false)) {
					ConfigurationSection s = rs.getConfigurationSection(name);
					if (s == null) continue;
					Room r = new Room(this, name);
					r.worldName = s.getString("world");
					if (s.getString("corner1") != null) r.c1 = Pos.parse(s.getString("corner1"));
					if (s.getString("corner2") != null) r.c2 = Pos.parse(s.getString("corner2"));
					if (s.getString("home") != null) r.home = Pos.parse(s.getString("home"));
					if (s.getString("output") != null) r.output = Pos.parse(s.getString("output"));
					if (s.getString("craft") != null) r.craftTable = Pos.parse(s.getString("craft"));
					if (s.getString("surplus") != null) r.surplusChest = Pos.parse(s.getString("surplus"));
					for (String k : s.getStringList("furnaces")) r.furnaces.add(Pos.parse(k));
					for (String k : s.getStringList("terminals")) r.terminals.add(Pos.parse(k));
					for (String k : s.getStringList("restock")) {
						String[] a1 = k.split("\\|");
						String[] a2 = a1[1].split(":");
						Material mm = Material.matchMaterial(a2[0]);
						if (mm != null) r.restock.computeIfAbsent(Pos.parse(a1[0]), z -> new LinkedHashMap<>()).put(mm, Integer.parseInt(a2[1]));
					}
					for (String k : s.getStringList("keep")) r.keepSet.add(Pos.parse(k));
					for (String k : s.getStringList("input")) r.inputSet.add(Pos.parse(k));
					for (String k : s.getStringList("first")) r.prioritySet.add(Pos.parse(k));
					for (String a : s.getStringList("assigned")) {
						String[] parts = a.split("\\|");
						Slot sl = Slot.parse(parts[1]);
						if (sl != null) r.assigned.put(Pos.parse(parts[0]), sl);
					}
					rooms.put(name, r);
				}
			} else if (y.getString("world") != null) {
				// migrate the v1 single-room file
				Room r = new Room(this, "main");
				r.worldName = y.getString("world");
				if (y.getString("corner1") != null) r.c1 = Pos.parse(y.getString("corner1"));
				if (y.getString("corner2") != null) r.c2 = Pos.parse(y.getString("corner2"));
				for (String a : y.getStringList("assigned")) {
					String[] parts = a.split(":");
					r.assigned.put(Pos.parse(parts[0]), Slot.cat(parts[1].toLowerCase()));
				}
				rooms.put("main", r);
				dirty = true;
				getLogger().info("Migrated your old single-room data to room 'main'.");
			}
		} catch (Exception e) {
			getLogger().warning("Could not fully read data.yml: " + e);
		}
	}

	private static void readIntMap(ConfigurationSection cs, Map<Material, Integer> into) {
		if (cs == null) return;
		for (String k : cs.getKeys(false)) { Material m = Material.matchMaterial(k); if (m != null) into.put(m, cs.getInt(k)); }
	}

	private void saveData() {
		YamlConfiguration y = new YamlConfiguration();
		for (Map.Entry<Material, Integer> e : watches.entrySet()) y.set("watch." + e.getKey().name(), e.getValue());
		for (Map.Entry<Material, Integer> e : pullRules.entrySet()) y.set("pull." + e.getKey().name(), e.getValue());
		for (Map.Entry<Material, Integer> e : surplusLimits.entrySet()) y.set("surplus-limits." + e.getKey().name(), e.getValue());
		for (Map.Entry<Material, Integer> e : compressRules.entrySet()) y.set("compress." + e.getKey().name(), e.getValue());
		for (Map.Entry<Material, Integer> e : smeltRules.entrySet()) y.set("smelt." + e.getKey().name(), e.getValue());
		for (Route r : routes.values()) {
			String b = "routes." + r.name + ".";
			y.set(b + "world", r.world);
			y.set(b + "dir", r.dir);
			y.set(b + "points", r.points.stream().map(Pos::str).toList());
		}
		for (Outpost o : outposts.values()) {
			String b = "outposts." + o.name + ".";
			y.set(b + "room", o.room);
			y.set(b + "world", o.world);
			y.set(b + "chests", o.chests.stream().map(Pos::str).toList());
			y.set(b + "allowed", o.allowed.stream().map(Material::name).toList());
			for (Map.Entry<Material, Integer> k : o.keep.entrySet()) y.set(b + "keep." + k.getKey().name(), k.getValue());
		}
		for (Map.Entry<Material, Integer> e : autoCraft.entrySet()) y.set("autocraft." + e.getKey().name(), e.getValue());
		for (Map.Entry<UUID, Set<String>> e : favorites.entrySet())
			y.set("favorites." + e.getKey(), new ArrayList<>(e.getValue()));
		for (Room r : rooms.values()) {
			String base = "rooms." + r.name + ".";
			if (r.worldName != null) y.set(base + "world", r.worldName);
			if (r.c1 != null) y.set(base + "corner1", r.c1.str());
			if (r.c2 != null) y.set(base + "corner2", r.c2.str());
			if (r.home != null) y.set(base + "home", r.home.str());
			if (r.output != null) y.set(base + "output", r.output.str());
			if (r.craftTable != null) y.set(base + "craft", r.craftTable.str());
			if (r.surplusChest != null) y.set(base + "surplus", r.surplusChest.str());
			y.set(base + "furnaces", r.furnaces.stream().map(Pos::str).toList());
			y.set(base + "terminals", r.terminals.stream().map(Pos::str).toList());
			List<String> rl = new ArrayList<>();
			for (Map.Entry<Pos, Map<Material, Integer>> rc : r.restock.entrySet())
				for (Map.Entry<Material, Integer> rr : rc.getValue().entrySet()) rl.add(rc.getKey().str() + "|" + rr.getKey().name() + ":" + rr.getValue());
			y.set(base + "restock", rl);
			y.set(base + "assigned", new ArrayList<>(r.assignmentsSerialized()));
			y.set(base + "keep", r.keepSet.stream().map(Pos::str).sorted().toList());
			y.set(base + "input", r.inputSet.stream().map(Pos::str).sorted().toList());
			y.set(base + "first", r.prioritySet.stream().map(Pos::str).sorted().toList());
		}
		try { y.save(dataFile); } catch (IOException e) { getLogger().warning("Could not save data.yml: " + e); }
	}

	private void backupData() {
		lastBackup = System.currentTimeMillis();
		if (dataFile == null || !dataFile.exists()) return;
		try {
			File dir = new File(getDataFolder(), "backups");
			dir.mkdirs();
			String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
			Files.copy(dataFile.toPath(), new File(dir, "data-" + stamp + ".yml").toPath(), StandardCopyOption.REPLACE_EXISTING);
			File[] files = dir.listFiles((d, n) -> n.startsWith("data-") && n.endsWith(".yml"));
			if (files != null && files.length > 10) {
				Arrays.sort(files, Comparator.comparing(File::getName));
				for (int i = 0; i < files.length - 10; i++) files[i].delete();
			}
		} catch (IOException e) {
			getLogger().warning("Backup failed: " + e);
		}
	}

	private void appendLines(File f, List<String> lines) {
		if (lines.isEmpty() || f == null) return;
		try {
			if (f.exists() && f.length() > 2_000_000) {
				Files.move(f.toPath(), new File(getDataFolder(), f.getName().replace(".log", ".old.log")).toPath(), StandardCopyOption.REPLACE_EXISTING);
			}
			Files.write(f.toPath(), (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8),
				StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException e) {
			getLogger().warning("Could not write " + f.getName() + ": " + e);
		}
		lines.clear();
	}

	private void flushLog() {
		appendLines(logFile, pendingLog);
		appendLines(historyFile, pendingHistory);
	}

	private List<String> readTail(File f, int max) {
		try {
			if (!f.exists()) return new ArrayList<>();
			List<String> all = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
			return new ArrayList<>(all.subList(Math.max(0, all.size() - max), all.size()));
		} catch (IOException e) {
			return new ArrayList<>();
		}
	}

	// ---------------------------------------------------------------- settings stored by command (settings.yml)

	private record Def(String type, String desc, double min, double max, List<String> options) {}
	private static final Map<String, Def> DEFS = new LinkedHashMap<>();
	private static void def(String k, String t, String d, double mi, double ma, List<String> o) { DEFS.put(k, new Def(t, d, mi, ma, o)); }
	static {
		def("sort-mode", "enum", "how chests are assigned", 0, 0, List.of("category", "item", "smart"));
		def("fill-strategy", "enum", "which chest gets filled first", 0, 0, List.of("nearest", "fullest"));
		def("max-golems", "int", "golems working at once per room", 1, 32, null);
		def("walk-speed", "double", "golem walking speed multiplier", 0.3, 3, null);
		def("reach", "double", "how close a golem gets to open a chest", 1, 6, null);
		def("tick-interval", "int", "how often golems think (ticks)", 1, 100, null);
		def("scan-interval-ticks", "int", "how often the room is re-scanned (ticks)", 20, 2400, null);
		def("task-timeout-seconds", "int", "give up on a trip after this long", 5, 300, null);
		def("blacklist-seconds", "int", "ignore a failed chest for this long", 0, 3600, null);
		def("vertical-padding", "int", "extra blocks above/below the room that count", 0, 300, null);
		def("home-idle-seconds", "int", "idle golems walk home after this long", 0, 600, null);
		def("auto-claim-chests", "bool", "claim empty chests automatically", 0, 0, null);
		def("fix-misfiled", "bool", "move items that are in the wrong chest", 0, 0, null);
		def("merge-stacks", "bool", "combine half-full stacks across chests", 0, 0, null);
		def("sort-within-chest", "bool", "merge and alphabetize inside each chest", 0, 0, null);
		def("collect-dropped-items", "bool", "pick up items on the floor", 0, 0, null);
		def("enchanted-items", "enum", "enchanted items: own chests, review chest, or sort like normal", 0, 0, List.of("separate", "review", "normal"));
		def("damaged-threshold", "int", "gear below this % durability goes to the damaged chest (0 = off)", 0, 100, null);
		def("sort-colors", "bool", "wool, concrete, terracotta, glass and dyes get their own chests (colors in order)", 0, 0, null);
		def("flag-custom-named", "bool", "send renamed items to review", 0, 0, null);
		def("auto-golems", "bool", "spawn/remove golems by backlog (needs /sorter sethome)", 0, 0, null);
		def("auto-golem-threshold", "int", "backlog size that spawns another golem", 1, 500, null);
		def("auto-golem-despawn-seconds", "int", "remove spare golems after this long idle", 5, 3600, null);
		def("fetch-reach", "double", "how close a golem gets to hand over items", 1, 8, null);
		def("fetch-fallback", "enum", "if a golem can't reach you", 0, 0, List.of("deliver", "return"));
		def("fetch-to-output", "bool", "deliver requests to the output chest when one is set", 0, 0, null);
		def("carry-stacks", "int", "stacks a golem carries per trip (same destination)", 1, 9, null);
		def("stuck-rescue", "bool", "teleport stuck golems next to their chest", 0, 0, null);
		def("stuck-seconds", "int", "how long a golem must be stuck before it is rescued", 5, 600, null);
		def("teleport-when-no-route", "bool", "teleport golems that have no walking route to a chest (e.g. another floor)", 0, 0, null);
		def("golem-click-sneak", "bool", "must sneak (shift) + right-click a golem to open the menu", 0, 0, null);
		def("golems-no-collide", "bool", "golems pass through each other so they never block each other", 0, 0, null);
		def("one-chest-per-category", "bool", "use one chest per category/item until it is really full", 0, 0, null);
		def("consolidate-chests", "bool", "merge duplicate category chests when one is enough", 0, 0, null);
		def("outpost-trips", "bool", "golems may leave the room to pull from outposts (farm chests)", 0, 0, null);
		def("trip-invulnerable", "bool", "golems can't be killed while away from the room", 0, 0, null);
		def("trip-load-chunks", "bool", "keep chunks loaded around a golem on an outpost trip", 0, 0, null);
		def("trip-chunk-radius", "int", "chunks kept loaded around a golem on a trip", 0, 3, null);
		def("route-min-distance", "int", "trips shorter than this ignore marked routes", 5, 300, null);
		def("route-snap", "int", "how close a route must start/end to the places it connects", 5, 300, null);
		def("smelting", "bool", "golems feed and empty marked furnaces", 0, 0, null);
		def("compress-enabled", "bool", "golems compress items into blocks (see /sorter compress)", 0, 0, null);
		def("auto-craft", "bool", "golems keep stocked items topped up by crafting (see /sorter autocraft)", 0, 0, null);
		def("unpack-shulkers", "bool", "golems empty shulker boxes and sort what's inside", 0, 0, null);
		def("golem-click-menu", "bool", "right-click a golem with an empty hand to open the menu", 0, 0, null);
		def("effects", "bool", "sounds and particles", 0, 0, null);
		def("log-moves", "bool", "write moves.log", 0, 0, null);
		def("alerts", "bool", "warn ops about full categories / low stock", 0, 0, null);
		def("backup-interval-minutes", "int", "how often data is backed up", 1, 1440, null);
		def("keep-tag", "text", "chest name that means never touch", 0, 0, null);
		def("input-tag", "text", "chest name that means always empty", 0, 0, null);
		def("priority-tag", "text", "chest name that means empty first", 0, 0, null);
	}

	private void applyOverlay() {
		for (String k : overlay.getKeys(false)) {
			if (overlay.isConfigurationSection(k)) {
				getConfig().set(k, null);
				ConfigurationSection cs = getConfig().createSection(k);
				for (Map.Entry<String, Object> e : Objects.requireNonNull(overlay.getConfigurationSection(k)).getValues(false).entrySet())
					cs.set(e.getKey(), e.getValue());
			} else {
				getConfig().set(k, overlay.get(k));
			}
		}
	}

	private void setOverlay(String key, Object value) {
		if (value instanceof Map<?, ?> m) {
			getConfig().set(key, null);
			overlay.set(key, null);
			ConfigurationSection cs = getConfig().createSection(key);
			ConfigurationSection os = overlay.createSection(key);
			for (Map.Entry<?, ?> e : m.entrySet()) {
				cs.set(String.valueOf(e.getKey()), e.getValue());
				os.set(String.valueOf(e.getKey()), e.getValue());
			}
		} else {
			getConfig().set(key, value);
			overlay.set(key, value);
		}
		try { overlay.save(settingsFile); } catch (IOException e) { getLogger().warning("Could not save settings.yml: " + e); }
	}

	private Object parseSetting(Def d, String raw) {
		String s = raw.trim();
		switch (d.type()) {
			case "bool" -> {
				if (List.of("true", "on", "yes", "1").contains(s.toLowerCase())) return true;
				if (List.of("false", "off", "no", "0").contains(s.toLowerCase())) return false;
				throw new IllegalArgumentException("Use true or false.");
			}
			case "int" -> {
				int v;
				try { v = Integer.parseInt(s); } catch (NumberFormatException e) { throw new IllegalArgumentException("That must be a whole number."); }
				if (v < d.min() || v > d.max()) throw new IllegalArgumentException("Pick a number from " + (int) d.min() + " to " + (int) d.max() + ".");
				return v;
			}
			case "double" -> {
				double v;
				try { v = Double.parseDouble(s); } catch (NumberFormatException e) { throw new IllegalArgumentException("That must be a number."); }
				if (v < d.min() || v > d.max()) throw new IllegalArgumentException("Pick a number from " + d.min() + " to " + d.max() + ".");
				return v;
			}
			case "enum" -> {
				if (!d.options().contains(s.toLowerCase())) throw new IllegalArgumentException("Choose one of: " + String.join(", ", d.options()));
				return s.toLowerCase();
			}
			default -> { return s; }
		}
	}

	// ---------------------------------------------------------------- helpers

	private Room roomAt(Location l) {
		for (Room r : rooms.values()) if (r.inRoom(l)) return r;
		return null;
	}

	private Room resolveRoom(CommandSender sender, String[] a, int idx, boolean create) {
		if (a.length > idx) {
			String n = a[idx].toLowerCase();
			Room r = rooms.get(n);
			if (r == null && create) { r = new Room(this, n); rooms.put(n, r); }
			if (r == null) sender.sendMessage("[CopperSorter] No room called '" + n + "'. Rooms: " + String.join(", ", rooms.keySet()));
			return r;
		}
		if (sender instanceof Player p) {
			Room r = roomAt(p.getLocation());
			if (r != null) return r;
		}
		Room main = rooms.get("main");
		if (main != null) return main;
		if (!rooms.isEmpty() && !create) return rooms.values().iterator().next();
		if (create) { Room r = new Room(this, "main"); rooms.put("main", r); return r; }
		sender.sendMessage("[CopperSorter] No sorting room yet. Use /sorter setcorner1 and /sorter setcorner2.");
		return null;
	}

	private boolean need(CommandSender s, String perm) {
		if (s.hasPermission(perm) || s.hasPermission("coppersorter.admin")) return true;
		s.sendMessage("[CopperSorter] You don't have permission for that.");
		return false;
	}

	// ---------------------------------------------------------------- commands

	@Override
	public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
		if (a.length == 0) {
			sender.sendMessage("[CopperSorter] /sorter <find|get|menu|pathstick|route|terminal|outpost|pull|restock|surplus|compress|smelt|furnace|craft|autocraft|craftingtable|deposit|output|history|settings|set|reset|dedicated|nevermove|flagged|category|override|chest|watch|unwatch|watchlist|status|stats|log|setcorner1|setcorner2|sethome|rooms|deleteroom|adopt|forget|pause|resume|reload|backup>");
			return true;
		}
		String sub = a[0].toLowerCase();
		switch (sub) {
			case "setcorner1", "setcorner2", "sethome" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only."); return true; }
				Room r;
				if (a.length > 1) r = resolveRoom(sender, a, 1, true);
				else {
					r = roomAt(p.getLocation());
					if (r == null) r = rooms.computeIfAbsent("main", k -> new Room(this, k));
				}
				if (r == null) return true;
				Pos pos = new Pos(p.getLocation().getBlockX(), p.getLocation().getBlockY(), p.getLocation().getBlockZ());
				if (r.worldName != null && !r.worldName.equals(p.getWorld().getName())) { r.c1 = r.c2 = r.home = null; r.assigned.clear(); }
				r.worldName = p.getWorld().getName();
				if (sub.equals("setcorner1")) r.c1 = pos; else if (sub.equals("setcorner2")) r.c2 = pos; else r.home = pos;
				markDirty();
				p.sendMessage("[CopperSorter] " + sub + " set at " + pos.str() + " for room '" + r.name + "'"
					+ (r.hasRoom() ? " - room is active." : "."));
			}
			case "rooms" -> {
				if (rooms.isEmpty()) sender.sendMessage("[CopperSorter] No rooms yet.");
				for (Room r : rooms.values()) sender.sendMessage("[CopperSorter] " + r.name + ": "
					+ (r.hasRoom() ? r.c1.str() + " -> " + r.c2.str() + " in " + r.worldName : "corners not set"));
			}
			case "deleteroom" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (a.length < 2) { sender.sendMessage("[CopperSorter] /sorter deleteroom <name>"); return true; }
				Room r = rooms.remove(a[1].toLowerCase());
				if (r == null) sender.sendMessage("[CopperSorter] No such room.");
				else { r.shutdown(); markDirty(); sender.sendMessage("[CopperSorter] Room '" + r.name + "' deleted (your chests are untouched)."); }
			}
			case "status" -> {
				if (rooms.isEmpty()) { sender.sendMessage("[CopperSorter] No rooms yet."); return true; }
				Collection<Room> list = a.length > 1 ? (resolveRoom(sender, a, 1, false) == null ? List.of() : List.of(resolveRoom(sender, a, 1, false))) : rooms.values();
				for (Room r : list) for (String l : r.statusLines()) sender.sendMessage("[CopperSorter] " + l);
				sender.sendMessage("[CopperSorter] mode: " + mode + " | items moved: " + stats.total + " (" + stats.today() + " today)");
			}
			case "pathstick" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only."); return true; }
				p.getInventory().addItem(makePathStick());
				p.sendMessage("[CopperSorter] Here is your path stick. Right-click blocks to mark a route golems will walk.");
			}
			case "route" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				String op = a.length > 1 ? a[1].toLowerCase() : "list";
				switch (op) {
					case "list" -> {
						if (routes.isEmpty()) sender.sendMessage("[CopperSorter] No routes yet. Get the stick with /sorter pathstick.");
						for (Route r : routes.values()) sender.sendMessage("[CopperSorter] " + r.name + ": " + r.points.size() + " stops, " + dirName(r.dir)
							+ ", about " + (int) r.length() + " blocks (" + r.world + ")");
					}
					case "show" -> {
						if (!(sender instanceof Player p)) return true;
						if (!routeShow.remove(p.getUniqueId())) routeShow.add(p.getUniqueId());
						sender.sendMessage("[CopperSorter] Route preview " + (routeShow.contains(p.getUniqueId()) ? "on" : "off") + " (it is always on while you hold the path stick).");
					}
					case "delete" -> {
						Route r = a.length > 2 ? routes.remove(a[2].toLowerCase()) : null;
						if (r == null) { sender.sendMessage("[CopperSorter] /sorter route delete <name>"); return true; }
						markDirty();
						sender.sendMessage("[CopperSorter] Route '" + r.name + "' deleted.");
					}
					case "dir" -> {
						Route r = a.length > 2 ? routes.get(a[2].toLowerCase()) : null;
						if (r == null || a.length < 4) { sender.sendMessage("[CopperSorter] /sorter route dir <name> <both|forward|reverse>"); return true; }
						r.dir = a[3].equalsIgnoreCase("forward") ? 1 : a[3].equalsIgnoreCase("reverse") ? 2 : 0;
						markDirty();
						sender.sendMessage("[CopperSorter] '" + r.name + "' is now " + dirName(r.dir) + ".");
					}
					default -> sender.sendMessage("[CopperSorter] /sorter route <list|show|delete|dir>");
				}
			}
			case "terminal" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only (look at a block)."); return true; }
				org.bukkit.block.Block b = p.getTargetBlockExact(6);
				if (b == null) { sender.sendMessage("[CopperSorter] Look at a block (within 6 blocks)."); return true; }
				Room r = roomAt(b.getLocation());
				if (r == null) { sender.sendMessage("[CopperSorter] That block isn't inside a sorting room."); return true; }
				Pos pos = new Pos(b.getX(), b.getY(), b.getZ());
				boolean remove = a.length > 1 && a[1].equalsIgnoreCase("remove");
				if (remove) { r.terminals.remove(pos); sender.sendMessage("[CopperSorter] Terminal removed."); }
				else { r.terminals.add(pos); sender.sendMessage("[CopperSorter] Terminal set. Right-clicking this block opens the storage menu."); }
				markDirty();
			}
			case "outpost" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				String op = a.length > 1 ? a[1].toLowerCase() : "list";
				if (op.equals("list")) {
					if (outposts.isEmpty()) sender.sendMessage("[CopperSorter] No outposts. Look at a farm chest and run /sorter outpost add <name>.");
					for (Outpost o : outposts.values()) sender.sendMessage("[CopperSorter] " + o.name + " (room " + o.room + "): " + o.chests.size() + " chest(s), "
						+ (o.allowed.isEmpty() ? "any item" : o.allowed.size() + " allowed item(s)") + (o.keep.isEmpty() ? "" : ", keeps " + o.keep));
					return true;
				}
				if (a.length < 3) { sender.sendMessage("[CopperSorter] /sorter outpost <add|delete|allow|deny|keep> <name> ..."); return true; }
				String on = a[2].toLowerCase();
				switch (op) {
					case "add" -> {
						if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only (look at a chest)."); return true; }
						org.bukkit.block.Block b = p.getTargetBlockExact(6);
						if (b == null) { sender.sendMessage("[CopperSorter] Look at a chest or barrel (within 6 blocks)."); return true; }
						String roomName = a.length > 3 ? a[3].toLowerCase() : null;
						if (roomName == null) {
							Room rr = roomAt(p.getLocation());
							roomName = rr != null ? rr.name : rooms.containsKey("main") ? "main" : rooms.isEmpty() ? "main" : rooms.keySet().iterator().next();
						}
						Room tmp = rooms.get(roomName);
						if (tmp == null) { sender.sendMessage("[CopperSorter] No room '" + roomName + "'. Make the sorting room first."); return true; }
						List<Pos> halves = tmp.halves(new Pos(b.getX(), b.getY(), b.getZ()));
						if (halves.isEmpty()) { sender.sendMessage("[CopperSorter] That isn't a chest or barrel."); return true; }
						Outpost o = outposts.computeIfAbsent(on, k -> new Outpost(k, tmp.name, p.getWorld().getName()));
						o.chests.addAll(halves);
						markDirty();
						sender.sendMessage("[CopperSorter] Chest added to outpost '" + on + "' (feeds room '" + o.room + "'). Allow items with /sorter outpost allow " + on + " <items>.");
					}
					case "delete" -> { sender.sendMessage(outposts.remove(on) != null ? "[CopperSorter] Outpost deleted." : "[CopperSorter] No such outpost."); markDirty(); }
					case "allow", "deny" -> {
						Outpost o = outposts.get(on);
						if (o == null || a.length < 4) { sender.sendMessage("[CopperSorter] /sorter outpost " + op + " <name> <items...>"); return true; }
						for (int i = 3; i < a.length; i++) {
							Material m = Material.matchMaterial(a[i]);
							if (m == null) { sender.sendMessage("[CopperSorter] Unknown item '" + a[i] + "'."); continue; }
							if (op.equals("allow")) o.allowed.add(m); else o.allowed.remove(m);
						}
						markDirty();
						sender.sendMessage("[CopperSorter] '" + on + "' now allows " + (o.allowed.isEmpty() ? "any item" : o.allowed.toString().toLowerCase()) + ".");
					}
					case "keep" -> {
						Outpost o = outposts.get(on);
						Material m = a.length > 3 ? Material.matchMaterial(a[3]) : null;
						if (o == null || m == null || a.length < 5) { sender.sendMessage("[CopperSorter] /sorter outpost keep <name> <item> <amount to always leave>"); return true; }
						try { o.keep.put(m, Math.max(0, Integer.parseInt(a[4]))); } catch (NumberFormatException ex) { sender.sendMessage("[CopperSorter] The amount must be a number."); return true; }
						markDirty();
						sender.sendMessage("[CopperSorter] Golems will always leave " + o.keep.get(m) + "x " + m.name().toLowerCase() + " in each '" + on + "' chest.");
					}
					default -> sender.sendMessage("[CopperSorter] /sorter outpost <add|delete|allow|deny|keep|list>");
				}
			}
			case "pull" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				String op = a.length > 1 ? a[1].toLowerCase() : "list";
				if (op.equals("list")) {
					if (pullRules.isEmpty()) sender.sendMessage("[CopperSorter] No pull rules. Example: /sorter pull add wheat 128");
					for (Map.Entry<Material, Integer> e : pullRules.entrySet()) sender.sendMessage("[CopperSorter] when " + e.getKey().name().toLowerCase() + " in storage is below " + e.getValue() + ", golems fetch more from outposts");
					return true;
				}
				Material m = a.length > 2 ? Material.matchMaterial(a[2]) : null;
				if (m == null) { sender.sendMessage("[CopperSorter] /sorter pull <add|remove|list> <item> [below]"); return true; }
				if (op.equals("remove")) { sender.sendMessage(pullRules.remove(m) != null ? "[CopperSorter] Rule removed." : "[CopperSorter] No such rule."); markDirty(); return true; }
				if (!op.equals("add") || a.length < 4) { sender.sendMessage("[CopperSorter] /sorter pull add <item> <below>"); return true; }
				try { pullRules.put(m, Math.max(1, Integer.parseInt(a[3]))); } catch (NumberFormatException ex) { sender.sendMessage("[CopperSorter] The amount must be a number."); return true; }
				markDirty();
				sender.sendMessage("[CopperSorter] When " + m.name().toLowerCase() + " drops below " + pullRules.get(m) + ", golems fetch more from your outposts.");
			}
			case "restock" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only (look at a chest)."); return true; }
				String op = a.length > 1 ? a[1].toLowerCase() : "list";
				org.bukkit.block.Block b = p.getTargetBlockExact(6);
				Room r = b == null ? roomAt(p.getLocation()) : roomAt(b.getLocation());
				if (r == null) { sender.sendMessage("[CopperSorter] Look at a chest inside a sorting room."); return true; }
				if (op.equals("list")) {
					if (r.restock.isEmpty()) sender.sendMessage("[CopperSorter] No restock chests. Look at a chest: /sorter restock add <item> <amount>");
					for (Map.Entry<Pos, Map<Material, Integer>> e : r.restock.entrySet()) sender.sendMessage("[CopperSorter] chest " + e.getKey().str() + " keeps " + e.getValue().toString().toLowerCase());
					return true;
				}
				if (b == null) { sender.sendMessage("[CopperSorter] Look at a chest or barrel (within 6 blocks)."); return true; }
				List<Pos> halves = r.halves(new Pos(b.getX(), b.getY(), b.getZ()));
				if (halves.isEmpty()) { sender.sendMessage("[CopperSorter] That isn't a chest or barrel."); return true; }
				Material m = a.length > 2 ? Material.matchMaterial(a[2]) : null;
				if (m == null) { sender.sendMessage("[CopperSorter] /sorter restock <add|remove|list> <item> [amount]"); return true; }
				Pos key = halves.get(0);
				if (op.equals("remove")) {
					Map<Material, Integer> mm = r.restock.get(key);
					if (mm != null) { mm.remove(m); if (mm.isEmpty()) r.restock.remove(key); }
					markDirty();
					sender.sendMessage("[CopperSorter] Restock rule removed.");
					return true;
				}
				if (!op.equals("add")) { sender.sendMessage("[CopperSorter] /sorter restock <add|remove|list> <item> [amount]"); return true; }
				int amount = m.getMaxStackSize();
				if (a.length > 3) try { amount = Math.max(1, Math.min(2304, Integer.parseInt(a[3]))); } catch (NumberFormatException ex) { sender.sendMessage("[CopperSorter] The amount must be a number."); return true; }
				r.restock.computeIfAbsent(key, z -> new LinkedHashMap<>()).put(m, amount);
				r.setChestRole(halves, "keep", null);
				markDirty();
				sender.sendMessage("[CopperSorter] Golems will keep this chest stocked with " + amount + "x " + m.name().toLowerCase() + " from storage.");
			}
			case "surplus" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				String op = a.length > 1 ? a[1].toLowerCase() : "list";
				switch (op) {
					case "list" -> {
						if (surplusLimits.isEmpty()) sender.sendMessage("[CopperSorter] No surplus limits. Example: /sorter surplus limit cobblestone 1728");
						for (Map.Entry<Material, Integer> e : surplusLimits.entrySet()) sender.sendMessage("[CopperSorter] more than " + e.getValue() + "x " + e.getKey().name().toLowerCase() + " goes to the surplus chest");
					}
					case "chest" -> {
						if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only (look at a chest)."); return true; }
						org.bukkit.block.Block b = p.getTargetBlockExact(6);
						Room r = b == null ? null : roomAt(b.getLocation());
						if (r == null) { sender.sendMessage("[CopperSorter] Look at a chest inside a sorting room."); return true; }
						List<Pos> halves = r.halves(new Pos(b.getX(), b.getY(), b.getZ()));
						if (halves.isEmpty()) { sender.sendMessage("[CopperSorter] That isn't a chest or barrel."); return true; }
						r.surplusChest = halves.get(0);
						r.setChestRole(halves, "keep", null);
						markDirty();
						sender.sendMessage("[CopperSorter] Surplus chest set. Extra items above your limits go here.");
					}
					case "limit" -> {
						Material m = a.length > 2 ? Material.matchMaterial(a[2]) : null;
						if (m == null || a.length < 4) { sender.sendMessage("[CopperSorter] /sorter surplus limit <item> <max to keep in storage>"); return true; }
						try { surplusLimits.put(m, Math.max(0, Integer.parseInt(a[3]))); } catch (NumberFormatException ex) { sender.sendMessage("[CopperSorter] The amount must be a number."); return true; }
						markDirty();
						sender.sendMessage("[CopperSorter] Anything above " + surplusLimits.get(m) + "x " + m.name().toLowerCase() + " will be moved to the surplus chest.");
					}
					case "remove" -> {
						Material m = a.length > 2 ? Material.matchMaterial(a[2]) : null;
						sender.sendMessage(m != null && surplusLimits.remove(m) != null ? "[CopperSorter] Limit removed." : "[CopperSorter] No such limit.");
						markDirty();
					}
					case "clear" -> {
						for (Room r : rooms.values()) r.surplusChest = null;
						markDirty();
						sender.sendMessage("[CopperSorter] Surplus chest cleared.");
					}
					default -> sender.sendMessage("[CopperSorter] /sorter surplus <chest|limit|remove|clear|list>");
				}
			}
			case "compress", "smelt" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				Map<Material, Integer> rules = sub.equals("compress") ? compressRules : smeltRules;
				String op = a.length > 1 ? a[1].toLowerCase() : "list";
				if (op.equals("list")) {
					if (rules.isEmpty()) sender.sendMessage("[CopperSorter] No " + sub + " rules. Example: /sorter " + sub + " add iron_ingot 64");
					for (Map.Entry<Material, Integer> e : rules.entrySet()) {
						Material res = sub.equals("compress") ? (compressFor(e.getKey()) == null ? null : compressFor(e.getKey()).result()) : smeltResult(e.getKey());
						sender.sendMessage("[CopperSorter] " + e.getKey().name().toLowerCase() + " above " + e.getValue() + " becomes " + (res == null ? "(no recipe!)" : res.name().toLowerCase()));
					}
					return true;
				}
				Material m = a.length > 2 ? Material.matchMaterial(a[2]) : null;
				if (m == null) { sender.sendMessage("[CopperSorter] /sorter " + sub + " <add|remove|list> <item> [keep this many loose]"); return true; }
				if (op.equals("remove")) { sender.sendMessage(rules.remove(m) != null ? "[CopperSorter] Rule removed." : "[CopperSorter] No such rule."); markDirty(); return true; }
				if (!op.equals("add")) { sender.sendMessage("[CopperSorter] /sorter " + sub + " <add|remove|list> <item> [keep]"); return true; }
				int keep = 64;
				if (a.length > 3) try { keep = Math.max(0, Integer.parseInt(a[3])); } catch (NumberFormatException ex) { sender.sendMessage("[CopperSorter] The amount must be a number."); return true; }
				Material res = sub.equals("compress") ? (compressFor(m) == null ? null : compressFor(m).result()) : smeltResult(m);
				if (res == null) { sender.sendMessage("[CopperSorter] There is no " + (sub.equals("compress") ? "4 or 9 into 1 block recipe" : "furnace recipe") + " for " + m.name().toLowerCase() + "."); return true; }
				rules.put(m, keep);
				markDirty();
				sender.sendMessage("[CopperSorter] Golems will turn " + m.name().toLowerCase() + " above " + keep + " into " + res.name().toLowerCase()
					+ (sub.equals("smelt") ? " using your marked furnaces (/sorter furnace add) and fuel from /sorter smeltfuel." : "."));
			}
			case "furnace" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only (look at a furnace)."); return true; }
				org.bukkit.block.Block b = p.getTargetBlockExact(6);
				if (b == null || b.getType() != Material.FURNACE) { sender.sendMessage("[CopperSorter] Look at a regular furnace (within 6 blocks)."); return true; }
				Room r = roomAt(b.getLocation());
				if (r == null) { sender.sendMessage("[CopperSorter] That furnace isn't inside a sorting room."); return true; }
				Pos pos = new Pos(b.getX(), b.getY(), b.getZ());
				if (a.length > 1 && a[1].equalsIgnoreCase("remove")) { r.furnaces.remove(pos); sender.sendMessage("[CopperSorter] Furnace removed from the golem list."); }
				else { r.furnaces.add(pos); sender.sendMessage("[CopperSorter] Golems will feed and empty this furnace (needs /sorter smelt rules)."); }
				markDirty();
			}
			case "craft" -> {
				if (!need(sender, "coppersorter.craft")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only."); return true; }
				if (a.length < 2) { sender.sendMessage("[CopperSorter] /sorter craft <item> [amount] [give]   (give = bring the result to me)"); return true; }
				Material mat = Material.matchMaterial(a[1]);
				if (mat == null) { sender.sendMessage("[CopperSorter] Unknown item '" + a[1] + "'."); return true; }
				int amount = 1;
				boolean give = false;
				for (int i = 2; i < a.length; i++) {
					if (a[i].equalsIgnoreCase("give")) give = true;
					else try { amount = Math.max(1, Math.min(2304, Integer.parseInt(a[i]))); } catch (NumberFormatException e) { sender.sendMessage("[CopperSorter] Amount must be a number."); return true; }
				}
				Room r = roomAt(p.getLocation());
				if (r == null) { sender.sendMessage("[CopperSorter] Stand inside a sorting room."); return true; }
				if (r.golems().isEmpty()) { sender.sendMessage("[CopperSorter] There are no copper golems inside this room right now."); return true; }
				r.requestCraft(p, mat, amount, give);
			}
			case "autocraft" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				String op = a.length > 1 ? a[1].toLowerCase() : "list";
				if (op.equals("list")) {
					if (autoCraft.isEmpty()) sender.sendMessage("[CopperSorter] No auto-craft rules. Add one: /sorter autocraft add <item> [keep at least]");
					for (Map.Entry<Material, Integer> e : autoCraft.entrySet())
						sender.sendMessage("[CopperSorter] keep at least " + e.getValue() + "x " + e.getKey().name().toLowerCase() + " in stock");
					return true;
				}
				Material mat = a.length > 2 ? Material.matchMaterial(a[2]) : null;
				if (mat == null) { sender.sendMessage("[CopperSorter] /sorter autocraft <add|remove|list> <item> [keep at least]"); return true; }
				if (op.equals("remove")) {
					sender.sendMessage(autoCraft.remove(mat) != null ? "[CopperSorter] Rule removed." : "[CopperSorter] No rule for that item.");
					markDirty();
					return true;
				}
				if (!op.equals("add")) { sender.sendMessage("[CopperSorter] /sorter autocraft <add|remove|list> <item> [keep at least]"); return true; }
				int min = mat.getMaxStackSize();
				if (a.length > 3) try { min = Math.max(1, Math.min(2304, Integer.parseInt(a[3]))); } catch (NumberFormatException e) { sender.sendMessage("[CopperSorter] The amount must be a number."); return true; }
				autoCraft.put(mat, min);
				markDirty();
				sender.sendMessage("[CopperSorter] Golems will keep at least " + min + "x " + mat.name().toLowerCase() + " in stock by crafting it from storage.");
				if (getServer().getRecipesFor(new ItemStack(mat)).isEmpty()) sender.sendMessage("[CopperSorter] Warning: that item has no crafting recipe, so nothing will happen.");
			}
			case "craftingtable" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only (look at a crafting table)."); return true; }
				if (a.length > 1 && a[1].equalsIgnoreCase("clear")) {
					Room r = roomAt(p.getLocation());
					if (r == null) { sender.sendMessage("[CopperSorter] Stand inside the sorting room."); return true; }
					r.craftTable = null;
					markDirty();
					sender.sendMessage("[CopperSorter] Crafting table cleared. Golems craft on the spot.");
					return true;
				}
				org.bukkit.block.Block b = p.getTargetBlockExact(6);
				if (b == null || b.getType() != Material.CRAFTING_TABLE) { sender.sendMessage("[CopperSorter] Look at a crafting table (within 6 blocks)."); return true; }
				Room r = roomAt(b.getLocation());
				if (r == null) { sender.sendMessage("[CopperSorter] That crafting table isn't inside a sorting room."); return true; }
				r.craftTable = new Pos(b.getX(), b.getY(), b.getZ());
				markDirty();
				sender.sendMessage("[CopperSorter] Golems will walk to this crafting table to craft.");
			}
			case "deposit" -> {
				if (!need(sender, "coppersorter.use")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only."); return true; }
				Room r = roomAt(p.getLocation());
				if (r == null) { sender.sendMessage("[CopperSorter] Stand inside a sorting room to drop items off."); return true; }
				openDeposit(p, r);
			}
			case "output" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only (look at a chest)."); return true; }
				if (a.length > 1 && a[1].equalsIgnoreCase("clear")) {
					Room r = roomAt(p.getLocation());
					if (r == null) { sender.sendMessage("[CopperSorter] Stand inside the sorting room."); return true; }
					r.output = null;
					markDirty();
					sender.sendMessage("[CopperSorter] Output chest cleared. Requests go to the player again.");
					return true;
				}
				org.bukkit.block.Block b = p.getTargetBlockExact(6);
				if (b == null) { sender.sendMessage("[CopperSorter] Look at a chest or barrel (within 6 blocks)."); return true; }
				Room r = roomAt(b.getLocation());
				if (r == null) { sender.sendMessage("[CopperSorter] That chest isn't inside a sorting room."); return true; }
				List<Pos> halves = r.halves(new Pos(b.getX(), b.getY(), b.getZ()));
				if (halves.isEmpty()) { sender.sendMessage("[CopperSorter] That isn't a chest or barrel."); return true; }
				r.output = halves.get(0);
				r.setChestRole(halves, "keep", null);
				markDirty();
				sender.sendMessage("[CopperSorter] Output chest set at " + r.output.str() + ". Requested items will be brought here.");
			}
			case "history" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				int n = 15;
				String who = null;
				for (int i = 1; i < a.length; i++) {
					try { n = Math.max(1, Math.min(40, Integer.parseInt(a[i]))); } catch (NumberFormatException e) { who = a[i].toLowerCase(); }
				}
				flushLog();
				List<String> lines = readTail(historyFile, 3000);
				if (who != null) { String w2 = who; lines.removeIf(l -> !l.toLowerCase().contains(w2)); }
				if (lines.isEmpty()) { sender.sendMessage("[CopperSorter] Nothing in the history yet."); return true; }
				for (String l : lines.subList(Math.max(0, lines.size() - n), lines.size())) sender.sendMessage(l);
			}
			case "settings" -> {
				int page = 1;
				if (a.length > 1) try { page = Math.max(1, Integer.parseInt(a[1])); } catch (NumberFormatException ignored) { }
				List<String> keys = new ArrayList<>(DEFS.keySet());
				int pages = (keys.size() + 9) / 10;
				page = Math.min(page, pages);
				sender.sendMessage("[CopperSorter] Settings page " + page + "/" + pages + " - change with /sorter set <name> <value>");
				for (int i = (page - 1) * 10; i < Math.min(keys.size(), page * 10); i++) {
					String k = keys.get(i);
					sender.sendMessage("  " + k + " = " + getConfig().get(k) + "  (" + DEFS.get(k).desc() + ")");
				}
				if (page == pages) sender.sendMessage("[CopperSorter] Lists: /sorter dedicated, nevermove, flagged, category, override. Chests: /sorter chest.");
			}
			case "set" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (a.length < 2 || !DEFS.containsKey(a[1].toLowerCase())) { sender.sendMessage("[CopperSorter] Unknown setting. See /sorter settings"); return true; }
				String key = a[1].toLowerCase();
				Def d = DEFS.get(key);
				if (a.length == 2) {
					sender.sendMessage("[CopperSorter] " + key + " = " + getConfig().get(key) + " (" + d.desc() + ")"
						+ (d.options() != null ? " options: " + String.join(", ", d.options()) : ""));
					return true;
				}
				Object val;
				try { val = parseSetting(d, String.join(" ", Arrays.copyOfRange(a, 2, a.length))); }
				catch (IllegalArgumentException ex) { sender.sendMessage("[CopperSorter] " + ex.getMessage()); return true; }
				setOverlay(key, val);
				loadSettings();
				if (key.equals("tick-interval")) startTasks();
				sender.sendMessage("[CopperSorter] " + key + " is now " + val + ".");
			}
			case "reset" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (a.length < 2) { sender.sendMessage("[CopperSorter] /sorter reset <setting|all>"); return true; }
				if (a[1].equalsIgnoreCase("all")) { for (String k : new ArrayList<>(overlay.getKeys(false))) overlay.set(k, null); }
				else overlay.set(a[1].toLowerCase(), null);
				try { overlay.save(settingsFile); } catch (IOException ignored) { }
				reloadConfig();
				applyOverlay();
				loadSettings();
				startTasks();
				sender.sendMessage("[CopperSorter] " + (a[1].equalsIgnoreCase("all") ? "All settings" : a[1]) + " reset to the config.yml default.");
			}
			case "dedicated", "nevermove", "flagged", "smeltfuel" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				String key = sub.equals("dedicated") ? "dedicated-materials" : sub.equals("nevermove") ? "never-move" : sub.equals("smeltfuel") ? "smelt-fuel" : "flagged-materials";
				String op = a.length > 1 ? a[1].toLowerCase() : "list";
				List<String> cur = new ArrayList<>(getConfig().getStringList(key));
				if (op.equals("list")) {
					sender.sendMessage("[CopperSorter] " + sub + " (" + cur.size() + "): " + (cur.isEmpty() ? "(none)" : String.join(", ", cur).toLowerCase()));
					return true;
				}
				if ((!op.equals("add") && !op.equals("remove")) || a.length < 3) { sender.sendMessage("[CopperSorter] /sorter " + sub + " <add|remove|list> <item...>"); return true; }
				int changed = 0;
				for (int i = 2; i < a.length; i++) {
					Material m = Material.matchMaterial(a[i]);
					if (m == null) { sender.sendMessage("[CopperSorter] Unknown item '" + a[i] + "'."); continue; }
					if (op.equals("add")) { if (!cur.contains(m.name())) { cur.add(m.name()); changed++; } }
					else if (cur.remove(m.name())) changed++;
				}
				setOverlay(key, cur);
				loadSettings();
				sender.sendMessage("[CopperSorter] " + sub + ": " + changed + " change(s), " + cur.size() + " item(s) in the list now.");
			}
			case "category" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				ConfigurationSection cs = getConfig().getConfigurationSection("custom-categories");
				Map<String, List<String>> map = new LinkedHashMap<>();
				if (cs != null) for (String k : cs.getKeys(false)) map.put(k.toLowerCase(), new ArrayList<>(cs.getStringList(k)));
				if (a.length < 2 || a[1].equalsIgnoreCase("list")) {
					sender.sendMessage("[CopperSorter] Built-in: " + String.join(", ", Categorizer.BUILTIN));
					for (Map.Entry<String, List<String>> e : map.entrySet()) sender.sendMessage("[CopperSorter] custom '" + e.getKey() + "' (" + e.getValue().size() + " items)");
					sender.sendMessage("[CopperSorter] /sorter category <name> <add|remove|show|delete> [items]");
					return true;
				}
				String name = a[1].toLowerCase();
				if (Categorizer.BUILTIN.contains(name)) { sender.sendMessage("[CopperSorter] '" + name + "' is built in. To move one item into it use /sorter override <item> " + name); return true; }
				String op = a.length > 2 ? a[2].toLowerCase() : "show";
				List<String> items = map.computeIfAbsent(name, k -> new ArrayList<>());
				switch (op) {
					case "show" -> { sender.sendMessage("[CopperSorter] " + name + ": " + (items.isEmpty() ? "(empty)" : String.join(", ", items).toLowerCase())); return true; }
					case "delete" -> { map.remove(name); sender.sendMessage("[CopperSorter] Category '" + name + "' deleted."); }
					case "add", "remove" -> {
						if (a.length < 4) { sender.sendMessage("[CopperSorter] /sorter category " + name + " " + op + " <item...>"); return true; }
						int changed = 0;
						for (int i = 3; i < a.length; i++) {
							Material m = Material.matchMaterial(a[i]);
							if (m == null) { sender.sendMessage("[CopperSorter] Unknown item '" + a[i] + "'."); continue; }
							if (op.equals("add")) { if (!items.contains(m.name())) { items.add(m.name()); changed++; } }
							else if (items.remove(m.name())) changed++;
						}
						sender.sendMessage("[CopperSorter] Category '" + name + "': " + changed + " change(s), " + items.size() + " item(s).");
					}
					default -> { sender.sendMessage("[CopperSorter] /sorter category <name> <add|remove|show|delete> [items]"); return true; }
				}
				setOverlay("custom-categories", map);
				loadSettings();
			}
			case "override" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				ConfigurationSection os = getConfig().getConfigurationSection("item-overrides");
				Map<String, Object> map = new LinkedHashMap<>();
				if (os != null) for (String k : os.getKeys(false)) map.put(k.toUpperCase(), os.getString(k));
				if (a.length < 2 || a[1].equalsIgnoreCase("list")) {
					sender.sendMessage("[CopperSorter] Overrides: " + (map.isEmpty() ? "(none)" : map.toString().toLowerCase()));
					sender.sendMessage("[CopperSorter] /sorter override <item> <category>  or  /sorter override remove <item>");
					return true;
				}
				if (a[1].equalsIgnoreCase("remove")) {
					Material m = a.length > 2 ? Material.matchMaterial(a[2]) : null;
					if (m == null || map.remove(m.name()) == null) { sender.sendMessage("[CopperSorter] No override for that item."); return true; }
					sender.sendMessage("[CopperSorter] Override for " + m.name().toLowerCase() + " removed.");
				} else {
					Material m = Material.matchMaterial(a[1]);
					if (m == null) { sender.sendMessage("[CopperSorter] Unknown item '" + a[1] + "'."); return true; }
					if (a.length < 3 || !allCategories.contains(a[2].toLowerCase())) { sender.sendMessage("[CopperSorter] Pick a category: " + String.join(", ", allCategories)); return true; }
					map.put(m.name(), a[2].toLowerCase());
					sender.sendMessage("[CopperSorter] " + m.name().toLowerCase() + " will always be sorted as '" + a[2].toLowerCase() + "'.");
				}
				setOverlay("item-overrides", map);
				loadSettings();
			}
			case "chest" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only (look at a chest)."); return true; }
				if (a.length < 2 || !List.of("keep", "input", "first", "assign", "clear").contains(a[1].toLowerCase())) {
					sender.sendMessage("[CopperSorter] Look at a chest, then: /sorter chest <keep|input|first|assign <category or item:name>|clear>");
					return true;
				}
				org.bukkit.block.Block b = p.getTargetBlockExact(6);
				if (b == null) { sender.sendMessage("[CopperSorter] Look at a chest or barrel (within 6 blocks)."); return true; }
				Room r = roomAt(b.getLocation());
				if (r == null) { sender.sendMessage("[CopperSorter] That chest isn't inside a sorting room."); return true; }
				List<Pos> halves = r.halves(new Pos(b.getX(), b.getY(), b.getZ()));
				if (halves.isEmpty()) { sender.sendMessage("[CopperSorter] That isn't a chest or barrel."); return true; }
				sender.sendMessage("[CopperSorter] " + r.setChestRole(halves, a[1].toLowerCase(), a.length > 2 ? a[2] : null));
			}
			case "watch" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				if (a.length < 3) { sender.sendMessage("[CopperSorter] /sorter watch <item> <minimum amount>"); return true; }
				Material mat = Material.matchMaterial(a[1]);
				if (mat == null) { sender.sendMessage("[CopperSorter] Unknown item '" + a[1] + "'."); return true; }
				try {
					watches.put(mat, Math.max(1, Integer.parseInt(a[2])));
				} catch (NumberFormatException e) { sender.sendMessage("[CopperSorter] Amount must be a number."); return true; }
				markDirty();
				sender.sendMessage("[CopperSorter] You'll be warned when " + mat.name().toLowerCase() + " drops below " + watches.get(mat) + ".");
			}
			case "unwatch" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				Material mat = a.length > 1 ? Material.matchMaterial(a[1]) : null;
				if (mat == null || watches.remove(mat) == null) { sender.sendMessage("[CopperSorter] That item isn't being watched."); return true; }
				markDirty();
				sender.sendMessage("[CopperSorter] Stopped watching " + mat.name().toLowerCase() + ".");
			}
			case "watchlist" -> {
				if (watches.isEmpty()) sender.sendMessage("[CopperSorter] Nothing is being watched. Use /sorter watch <item> <amount>.");
				for (Map.Entry<Material, Integer> e : watches.entrySet())
					sender.sendMessage("[CopperSorter] " + e.getKey().name().toLowerCase() + ": warn below " + e.getValue());
			}
			case "stats" -> {
				sender.sendMessage("[CopperSorter] Items moved: " + stats.total + " total, " + stats.today() + " today.");
				if (!stats.perCategory.isEmpty()) sender.sendMessage("[CopperSorter] By category: " + stats.perCategory);
				if (!stats.perGolem.isEmpty()) sender.sendMessage("[CopperSorter] By golem: " + stats.perGolem);
			}
			case "log" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				int n = 10;
				if (a.length > 1) try { n = Math.max(1, Math.min(50, Integer.parseInt(a[1]))); } catch (NumberFormatException ignored) { }
				List<String> lines = new ArrayList<>(recentLog);
				if (lines.isEmpty()) sender.sendMessage("[CopperSorter] Nothing logged yet.");
				for (String l : lines.subList(Math.max(0, lines.size() - n), lines.size())) sender.sendMessage(l);
			}
			case "adopt" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				Room r = resolveRoom(sender, a, 1, false);
				if (r == null) return true;
				sender.sendMessage("[CopperSorter] Adopted " + r.adopt() + " existing chests in '" + r.name + "' as category chests (by what's mostly inside).");
			}
			case "forget" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				Room r = resolveRoom(sender, a, 1, false);
				if (r == null) return true;
				r.assigned.clear();
				markDirty();
				sender.sendMessage("[CopperSorter] Cleared automatic chest assignments in '" + r.name + "'.");
			}
			case "pause" -> { if (need(sender, "coppersorter.admin")) { paused = true; sender.sendMessage("[CopperSorter] Paused."); } }
			case "resume" -> { if (need(sender, "coppersorter.admin")) { paused = false; sender.sendMessage("[CopperSorter] Resumed."); } }
			case "reload" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				reloadConfig();
				overlay = YamlConfiguration.loadConfiguration(settingsFile);
				applyOverlay();
				loadSettings();
				startTasks();
				sender.sendMessage("[CopperSorter] Config reloaded.");
			}
			case "backup" -> {
				if (!need(sender, "coppersorter.admin")) return true;
				saveData();
				backupData();
				sender.sendMessage("[CopperSorter] Backup saved in plugins/CopperSorter/backups.");
			}
			case "find" -> {
				if (!need(sender, "coppersorter.use")) return true;
				if (a.length < 2) { sender.sendMessage("[CopperSorter] /sorter find <item>"); return true; }
				Material mat = Material.matchMaterial(a[1]);
				if (mat == null) { sender.sendMessage("[CopperSorter] Unknown item '" + a[1] + "'."); return true; }
				int total = 0;
				List<String> lines = new ArrayList<>();
				Pos topPos = null;
				Room topRoom = null;
				for (Room r : rooms.values()) {
					List<Room.Found> found = r.find(mat);
					for (Room.Found f : found) total += f.count();
					for (int i = 0; i < Math.min(5, found.size()); i++) {
						Room.Found f = found.get(i);
						lines.add("  " + f.count() + "x at " + f.pos().str() + " (room " + r.name + ")");
					}
					if (!found.isEmpty() && topPos == null) { topPos = found.get(0).pos(); topRoom = r; }
				}
				if (total == 0) { sender.sendMessage("[CopperSorter] No " + mat.name().toLowerCase() + " found in storage."); return true; }
				sender.sendMessage("[CopperSorter] " + total + "x " + mat.name().toLowerCase() + " in storage. Biggest stacks:");
				for (String l : lines.subList(0, Math.min(8, lines.size()))) sender.sendMessage(l);
				if (sender instanceof Player p && topPos != null && topRoom.world() != null && p.getWorld().equals(topRoom.world())) trail(p, topPos.center(topRoom.world()));
			}
			case "get" -> {
				if (!need(sender, "coppersorter.use")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only."); return true; }
				if (a.length < 2) { sender.sendMessage("[CopperSorter] /sorter get <item> [amount]"); return true; }
				Material mat = Material.matchMaterial(a[1]);
				if (mat == null) { sender.sendMessage("[CopperSorter] Unknown item '" + a[1] + "'."); return true; }
				int amount = mat.getMaxStackSize();
				if (a.length > 2) try { amount = Math.max(1, Math.min(2304, Integer.parseInt(a[2]))); } catch (NumberFormatException e) { sender.sendMessage("[CopperSorter] Amount must be a number."); return true; }
				Room r = roomAt(p.getLocation());
				if (r == null) { sender.sendMessage("[CopperSorter] Stand inside a sorting room so a golem can find you."); return true; }
				if (r.golems().isEmpty()) { sender.sendMessage("[CopperSorter] There are no copper golems inside this room right now."); return true; }
				if (r.totals().getOrDefault(mat, 0) == 0) {
					for (Room o : rooms.values()) {
						int n = o == r ? 0 : o.totals().getOrDefault(mat, 0);
						if (n > 0) { sender.sendMessage("[CopperSorter] None in this room, but room '" + o.name + "' has " + n + "x. Golems only fetch from the room you're standing in."); return true; }
					}
					sender.sendMessage("[CopperSorter] No " + mat.name().toLowerCase() + " in this room's storage.");
					return true;
				}
				r.requestFetch(p, mat, amount);
			}
			case "menu" -> {
				if (!need(sender, "coppersorter.use")) return true;
				if (!(sender instanceof Player p)) { sender.sendMessage("[CopperSorter] Players only."); return true; }
				Room r = roomAt(p.getLocation());
				if (r == null) { sender.sendMessage("[CopperSorter] Stand inside a sorting room to open the menu."); return true; }
				String filter = a.length > 1 ? String.join(" ", Arrays.copyOfRange(a, 1, a.length)).toLowerCase() : "";
				Menu m = new Menu();
				m.room = r;
				if (!filter.isEmpty()) { m.mode = "search"; m.search = filter; }
				openStorage(p, m);
			}
			default -> sender.sendMessage("[CopperSorter] Unknown subcommand.");
		}
		return true;
	}

	private void trail(Player p, Location target) {
		try {
			Location from = p.getEyeLocation().add(0, -0.4, 0);
			int steps = 40;
			for (int i = 1; i <= steps; i++) {
				double t = i / (double) steps;
				Location l = from.clone().add(target.clone().subtract(from).toVector().multiply(t));
				p.spawnParticle(Particle.END_ROD, l, 1, 0, 0, 0, 0);
			}
			p.spawnParticle(Particle.HAPPY_VILLAGER, target, 20, 0.4, 0.4, 0.4, 0);
		} catch (Throwable ignored) { }
	}

	// ---------------------------------------------------------------- menus

	private enum View { STORAGE, CATEGORIES, SETTINGS }

	private static final class Menu implements InventoryHolder {
		Inventory inv;
		Room room;
		View view = View.STORAGE;
		String mode = "all";          // all | favorites | category | search
		String category = "";
		String search = "";
		boolean byName = false;
		int page = 0;
		final List<String> keys = new ArrayList<>();
		final List<ItemStack> pageKeys = new ArrayList<>();
		@Override public Inventory getInventory() { return inv; }
	}

	private static final class DepositHolder implements InventoryHolder {
		Inventory inv;
		Room room;
		@Override public Inventory getInventory() { return inv; }
	}

	private record AmountPrompt(Menu menu, ItemStack key) {}
	private final Map<UUID, Menu> searching = new HashMap<>();
	private final Map<UUID, AmountPrompt> amountPrompts = new HashMap<>();
	private final Map<UUID, Set<String>> favorites = new HashMap<>();

	private boolean isAdmin(Player p) { return p.hasPermission("coppersorter.admin"); }

	private static Material iconFor(String cat) {
		return switch (cat) {
			case "ores" -> Material.DIAMOND;
			case "food" -> Material.BREAD;
			case "tools" -> Material.IRON_PICKAXE;
			case "weapons" -> Material.IRON_SWORD;
			case "armor" -> Material.IRON_CHESTPLATE;
			case "wood" -> Material.OAK_LOG;
			case "wool" -> Material.WHITE_WOOL;
			case "concrete" -> Material.WHITE_CONCRETE;
			case "terracotta" -> Material.TERRACOTTA;
			case "glass" -> Material.GLASS;
			case "dyes" -> Material.RED_DYE;
			case "books" -> Material.ENCHANTED_BOOK;
			case "enchanted" -> Material.ENCHANTING_TABLE;
			case "damaged" -> Material.ANVIL;
			case "redstone" -> Material.REDSTONE;
			case "building" -> Material.BRICKS;
			case "misc" -> Material.CHEST;
			case "review" -> Material.ENDER_EYE;
			default -> Material.BOOK;
		};
	}

	@SuppressWarnings("deprecation")
	private static ItemStack named(Material m, String name, String... lore) {
		ItemStack it = new ItemStack(m);
		ItemMeta meta = it.getItemMeta();
		if (meta != null) {
			meta.setDisplayName(name);
			if (lore.length > 0) meta.setLore(List.of(lore));
			it.setItemMeta(meta);
		}
		return it;
	}

	private static boolean isFav(Set<String> fav, ItemStack key) {
		return fav.contains(Variants.key(key)) || fav.contains(key.getType().name());
	}

	@SuppressWarnings("deprecation")
	private void openStorage(Player p, Menu m) {
		m.view = View.STORAGE;
		Map<ItemStack, Integer> totals = m.room.variantTotals();
		Set<String> fav = favorites.getOrDefault(p.getUniqueId(), new HashSet<>());
		List<Map.Entry<ItemStack, Integer>> entries = new ArrayList<>();
		switch (m.mode) {
			case "favorites" -> { for (Map.Entry<ItemStack, Integer> e : totals.entrySet()) if (isFav(fav, e.getKey())) entries.add(e); }
			case "category" -> { for (Map.Entry<ItemStack, Integer> e : totals.entrySet()) if (categoryOf(e.getKey()).equals(m.category)) entries.add(e); }
			case "search" -> {
				String q = m.search.toLowerCase().trim().replace('_', ' ');
				for (Map.Entry<ItemStack, Integer> e : totals.entrySet()) if (Variants.searchText(e.getKey()).contains(q)) entries.add(e);
			}
			default -> entries.addAll(totals.entrySet());
		}
		if (m.byName) entries.sort(Comparator.comparing((Map.Entry<ItemStack, Integer> e) -> Variants.sortName(e.getKey())));
		else entries.sort((x, y) -> !y.getValue().equals(x.getValue()) ? y.getValue() - x.getValue()
			: Variants.sortName(x.getKey()).compareTo(Variants.sortName(y.getKey())));

		int pages = Math.max(1, (entries.size() + 35) / 36);
		m.page = Math.max(0, Math.min(m.page, pages - 1));
		String title = "Storage" + switch (m.mode) {
			case "favorites" -> " - favorites";
			case "category" -> " - " + m.category;
			case "search" -> " - \"" + m.search + "\"";
			default -> "";
		};
		Inventory inv = Bukkit.createInventory(m, 54, title.length() > 32 ? title.substring(0, 32) : title);
		m.inv = inv;
		m.pageKeys.clear();
		for (int i = 0; i < 36; i++) {
			int idx = m.page * 36 + i;
			if (idx >= entries.size()) break;
			ItemStack key = entries.get(idx).getKey();
			int count = entries.get(idx).getValue();
			ItemStack icon = key.clone();
			icon.setAmount(1);
			ItemMeta meta = icon.getItemMeta();
			if (meta != null) {
				List<String> lore = meta.hasLore() && meta.getLore() != null ? new ArrayList<>(meta.getLore()) : new ArrayList<>();
				lore.add("");
				lore.add("In storage: " + count);
				lore.add("Left click: 1 stack  |  Right click: 16");
				lore.add("Shift + left: everything (max 27 stacks)");
				lore.add("Press Q: custom amount  |  Press F: where is it?");
				lore.add(isFav(fav, key) ? "* Favorite - shift + right click to remove" : "Shift + right click: add to favorites");
				meta.setLore(lore);
				icon.setItemMeta(meta);
			}
			inv.setItem(i, icon);
			m.pageKeys.add(key);
		}
		inv.setItem(36, named(Material.ARROW, "Previous page"));
		inv.setItem(37, named(Material.BOOKSHELF, "Browse by category"));
		inv.setItem(38, named(Material.NETHER_STAR, "Favorites"));
		inv.setItem(39, named(Material.OAK_SIGN, "Search", "Click, then type the item name in chat"));
		inv.setItem(40, named(Material.PAPER, "Page " + (m.page + 1) + "/" + pages + " - " + entries.size() + " item type(s)", "Click: show everything"));
		inv.setItem(41, named(Material.ARROW, "Next page"));
		inv.setItem(42, named(Material.COMPARATOR, "Sorted by: " + (m.byName ? "name" : "amount"), "Click to switch"));
		inv.setItem(45, named(Material.HOPPER, "Drop-off window", "Put items in, golems sort them"));
		if (p.hasPermission("coppersorter.craft") || isAdmin(p)) inv.setItem(46, named(Material.CRAFTING_TABLE, "Craft something", "Click, then type what to craft in chat"));
		if (isAdmin(p)) inv.setItem(47, named(Material.COMMAND_BLOCK, "Settings"));
		inv.setItem(53, named(Material.BOOK, "Tips", "Left click: 1 stack  |  Right click: 16", "Q: custom amount  |  F: where is it", "Shift + right click: favorite"));
		p.openInventory(inv);
	}

	private void openCategories(Player p, Menu m) {
		m.view = View.CATEGORIES;
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (String c : allCategories) counts.put(c, 0);
		for (Map.Entry<ItemStack, Integer> e : m.room.variantTotals().entrySet()) counts.merge(categoryOf(e.getKey()), e.getValue(), Integer::sum);
		Inventory inv = Bukkit.createInventory(m, 54, "Storage - categories");
		m.inv = inv;
		m.keys.clear();
		int i = 0;
		for (Map.Entry<String, Integer> e : counts.entrySet()) {
			if (i >= 45) break;
			inv.setItem(i, named(iconFor(e.getKey()), e.getKey(), "Items in storage: " + e.getValue(), "Click to browse"));
			m.keys.add(e.getKey());
			i++;
		}
		inv.setItem(49, named(Material.ARROW, "Back to all items"));
		p.openInventory(inv);
	}

	private void openSettings(Player p, Menu m) {
		m.view = View.SETTINGS;
		m.keys.clear();
		Inventory inv = Bukkit.createInventory(m, 54, "CopperSorter settings");
		m.inv = inv;
		int i = 0;
		for (Map.Entry<String, Def> e : DEFS.entrySet()) {
			if (i >= 45) break;
			String k = e.getKey();
			Def d = e.getValue();
			Object cur = getConfig().get(k);
			Material icon = switch (d.type()) {
				case "bool" -> Boolean.TRUE.equals(cur) ? Material.LIME_DYE : Material.GRAY_DYE;
				case "enum" -> Material.COMPARATOR;
				case "text" -> Material.NAME_TAG;
				default -> Material.PAPER;
			};
			List<String> lore = new ArrayList<>();
			lore.add("Now: " + cur);
			lore.add(d.desc());
			switch (d.type()) {
				case "bool" -> lore.add("Click: turn on/off");
				case "enum" -> lore.add("Click: next option  |  Right click: previous");
				case "text" -> lore.add("Change with /sorter set " + k + " <value>");
				default -> { lore.add("Left click: up  |  Right click: down"); lore.add("Shift: change 5x faster"); }
			}
			inv.setItem(i, named(icon, k, lore.toArray(new String[0])));
			m.keys.add(k);
			i++;
		}
		inv.setItem(45, named(Material.ARROW, "Back to storage"));
		inv.setItem(47, named(paused ? Material.LIME_CONCRETE : Material.RED_CONCRETE, paused ? "Resume golems" : "Pause golems"));
		inv.setItem(48, named(Material.REPEATER, "Reload settings files"));
		inv.setItem(49, named(Material.CHEST, "Back up room data now"));
		p.openInventory(inv);
	}

	private void openDeposit(Player p, Room room) {
		DepositHolder h = new DepositHolder();
		h.room = room;
		Inventory inv = Bukkit.createInventory(h, 54, "Drop-off: put items here");
		h.inv = inv;
		p.openInventory(inv);
		p.sendMessage("[CopperSorter] Put items in the window and close it. Golems will sort them.");
	}

	private void whereIs(Player p, Room room, ItemStack key) {
		List<Room.Found> found = room.findVariant(key);
		p.closeInventory();
		String nm = Variants.describe(key);
		if (found.isEmpty()) { p.sendMessage("[CopperSorter] No " + nm + " in storage."); return; }
		p.sendMessage("[CopperSorter] " + nm + " is in:");
		for (int i = 0; i < Math.min(3, found.size()); i++) p.sendMessage("  " + found.get(i).count() + "x at " + found.get(i).pos().str());
		World w = room.world();
		if (w != null && p.getWorld().equals(w)) trail(p, found.get(0).pos().center(w));
	}

	private void reloadAll() {
		reloadConfig();
		overlay = YamlConfiguration.loadConfiguration(settingsFile);
		applyOverlay();
		loadSettings();
		startTasks();
	}

	private void changeSetting(Player p, String key, ClickType ct) {
		Def d = DEFS.get(key);
		Object cur = getConfig().get(key);
		boolean up = ct != ClickType.RIGHT && ct != ClickType.SHIFT_RIGHT;
		boolean fast = ct.isShiftClick();
		Object val;
		switch (d.type()) {
			case "bool" -> val = !(cur instanceof Boolean b && b);
			case "enum" -> {
				List<String> o = d.options();
				int idx = Math.max(0, o.indexOf(String.valueOf(cur)));
				val = o.get((idx + (up ? 1 : o.size() - 1)) % o.size());
			}
			case "int" -> {
				int step = Math.max(1, (int) Math.round((d.max() - d.min()) / 20.0)) * (fast ? 5 : 1);
				int base = cur instanceof Number n ? n.intValue() : (int) d.min();
				val = (int) Math.max(d.min(), Math.min(d.max(), base + (up ? step : -step)));
			}
			case "double" -> {
				double step = Math.max(0.05, Math.round((d.max() - d.min()) / 20.0 * 20.0) / 20.0) * (fast ? 5 : 1);
				double base = cur instanceof Number n ? n.doubleValue() : d.min();
				val = Math.round(Math.max(d.min(), Math.min(d.max(), base + (up ? step : -step))) * 100.0) / 100.0;
			}
			default -> { p.sendMessage("[CopperSorter] Change this one with /sorter set " + key + " <value>"); return; }
		}
		setOverlay(key, val);
		loadSettings();
		if (key.equals("tick-interval")) startTasks();
	}

	@EventHandler
	public void onClick(InventoryClickEvent e) {
		if (!(e.getInventory().getHolder() instanceof Menu m)) return;
		e.setCancelled(true);
		if (!(e.getWhoClicked() instanceof Player p)) return;
		if (e.getClickedInventory() == null || e.getClickedInventory() != e.getInventory()) return;
		int slot = e.getRawSlot();
		ClickType ct = e.getClick();
		switch (m.view) {
			case SETTINGS -> {
				if (!isAdmin(p)) { p.closeInventory(); return; }
				if (slot == 45) { openStorage(p, m); return; }
				if (slot == 47) { paused = !paused; openSettings(p, m); return; }
				if (slot == 48) { reloadAll(); p.sendMessage("[CopperSorter] Settings reloaded."); openSettings(p, m); return; }
				if (slot == 49) { saveData(); backupData(); p.sendMessage("[CopperSorter] Backup saved."); return; }
				if (slot >= 0 && slot < m.keys.size()) { changeSetting(p, m.keys.get(slot), ct); openSettings(p, m); }
			}
			case CATEGORIES -> {
				if (slot == 49) { m.mode = "all"; m.page = 0; openStorage(p, m); return; }
				if (slot >= 0 && slot < m.keys.size()) { m.mode = "category"; m.category = m.keys.get(slot); m.page = 0; openStorage(p, m); }
			}
			default -> storageClick(p, m, slot, ct, e.getCurrentItem());
		}
	}

	private void storageClick(Player p, Menu m, int slot, ClickType ct, ItemStack it) {
		switch (slot) {
			case 36 -> { m.page--; openStorage(p, m); return; }
			case 37 -> { openCategories(p, m); return; }
			case 38 -> { m.mode = "favorites"; m.page = 0; openStorage(p, m); return; }
			case 39 -> {
				searching.put(p.getUniqueId(), m);
				p.closeInventory();
				p.sendMessage("[CopperSorter] Type the item name to search for in chat (or 'cancel').");
				return;
			}
			case 40 -> { m.mode = "all"; m.search = ""; m.page = 0; openStorage(p, m); return; }
			case 41 -> { m.page++; openStorage(p, m); return; }
			case 42 -> { m.byName = !m.byName; openStorage(p, m); return; }
			case 45 -> { p.closeInventory(); getServer().getScheduler().runTask(this, () -> openDeposit(p, m.room)); return; }
			case 46 -> {
				if (p.hasPermission("coppersorter.craft") || isAdmin(p)) {
					craftPrompts.put(p.getUniqueId(), m);
					p.closeInventory();
					p.sendMessage("[CopperSorter] What should golems craft? Type the item and an amount, like: piston 8   (add 'give' to have it brought to you), or 'cancel'.");
				}
				return;
			}
			case 47 -> { if (isAdmin(p)) openSettings(p, m); return; }
			default -> { }
		}
		if (slot < 0 || slot >= 36 || slot >= m.pageKeys.size()) return;
		ItemStack key = m.pageKeys.get(slot);
		if (ct == ClickType.SWAP_OFFHAND) { whereIs(p, m.room, key); return; }
		if (ct == ClickType.DROP || ct == ClickType.CONTROL_DROP) {
			int stock = m.room.variantTotals().getOrDefault(key, 0);
			if (stock <= 0) { p.sendMessage("[CopperSorter] None left."); return; }
			amountPrompts.put(p.getUniqueId(), new AmountPrompt(m, key));
			p.closeInventory();
			p.sendMessage("[CopperSorter] How many " + Variants.describe(key) + "? (" + stock + " in storage) Type a number in chat, or 'cancel'.");
			return;
		}
		if (ct == ClickType.SHIFT_RIGHT) {
			Set<String> fav = favorites.computeIfAbsent(p.getUniqueId(), k -> new LinkedHashSet<>());
			String fk = Variants.key(key);
			if (!fav.remove(fk) && !fav.remove(key.getType().name())) fav.add(fk);
			markDirty();
			openStorage(p, m);
			return;
		}
		int stack = key.getType().getMaxStackSize();
		int have = m.room.variantTotals().getOrDefault(key, 0);
		int amount = ct == ClickType.RIGHT ? Math.min(16, stack) : ct == ClickType.SHIFT_LEFT ? Math.min(have, stack * 27) : stack;
		amount = Math.min(amount, have);
		if (amount <= 0) { p.sendMessage("[CopperSorter] None left."); return; }
		m.room.requestFetch(p, key, amount);
	}

	@EventHandler
	public void onDrag(InventoryDragEvent e) {
		if (e.getInventory().getHolder() instanceof Menu) e.setCancelled(true);
	}

	@EventHandler
	public void onClose(InventoryCloseEvent e) {
		if (!(e.getInventory().getHolder() instanceof DepositHolder h)) return;
		if (!(e.getPlayer() instanceof Player p)) return;
		ItemStack[] items = e.getInventory().getContents();
		e.getInventory().clear();
		h.room.deposit(p, items);
	}

	@EventHandler
	@SuppressWarnings("deprecation")
	public void onChat(AsyncPlayerChatEvent e) {
		Menu cm = craftPrompts.get(e.getPlayer().getUniqueId());
		if (cm != null) {
			e.setCancelled(true);
			craftPrompts.remove(e.getPlayer().getUniqueId());
			String ctxt = e.getMessage().trim();
			Player cp = e.getPlayer();
			getServer().getScheduler().runTask(this, () -> {
				if (!ctxt.equalsIgnoreCase("cancel")) {
					String[] t = ctxt.split("\\s+");
					Material cmat = Material.matchMaterial(t[0]);
					int amt = 1;
					boolean give = false;
					for (int i = 1; i < t.length; i++) {
						if (t[i].equalsIgnoreCase("give")) give = true;
						else try { amt = Math.max(1, Math.min(2304, Integer.parseInt(t[i]))); } catch (NumberFormatException ignored) { }
					}
					if (cmat == null) cp.sendMessage("[CopperSorter] I don't know the item '" + t[0] + "'.");
					else if (cm.room.golems().isEmpty()) cp.sendMessage("[CopperSorter] There are no copper golems inside this room right now.");
					else cm.room.requestCraft(cp, cmat, amt, give);
				}
				openStorage(cp, cm);
			});
			return;
		}
		AmountPrompt ap = amountPrompts.get(e.getPlayer().getUniqueId());
		if (ap != null) {
			e.setCancelled(true);
			amountPrompts.remove(e.getPlayer().getUniqueId());
			String txt = e.getMessage().trim();
			Player pl = e.getPlayer();
			getServer().getScheduler().runTask(this, () -> {
				if (!txt.equalsIgnoreCase("cancel")) {
					try {
						int want = Integer.parseInt(txt);
						int have = ap.menu().room.variantTotals().getOrDefault(ap.key(), 0);
						int amt = Math.max(1, Math.min(Math.min(want, have), 2304));
						if (have <= 0) pl.sendMessage("[CopperSorter] None left.");
						else {
							if (amt != want) pl.sendMessage("[CopperSorter] Adjusted to " + amt + " (what's available, max 2304).");
							ap.menu().room.requestFetch(pl, ap.key(), amt);
						}
					} catch (NumberFormatException ex) {
						pl.sendMessage("[CopperSorter] That isn't a number, cancelled.");
					}
				}
				openStorage(pl, ap.menu());
			});
			return;
		}
		Menu m = searching.get(e.getPlayer().getUniqueId());
		if (m == null) return;
		e.setCancelled(true);
		searching.remove(e.getPlayer().getUniqueId());
		String text = e.getMessage().trim();
		Player p = e.getPlayer();
		getServer().getScheduler().runTask(this, () -> {
			if (!text.equalsIgnoreCase("cancel")) { m.mode = "search"; m.search = text.toLowerCase(); m.page = 0; }
			openStorage(p, m);
		});
	}

	@EventHandler
	public void onQuit(PlayerQuitEvent e) { searching.remove(e.getPlayer().getUniqueId()); amountPrompts.remove(e.getPlayer().getUniqueId()); craftPrompts.remove(e.getPlayer().getUniqueId()); }

	@EventHandler
	public void onGolemClick(PlayerInteractEntityEvent e) {
		if (!(e.getRightClicked() instanceof CopperGolem g)) return;
		if (e.getHand() != EquipmentSlot.HAND) return;
		if (!getConfig().getBoolean("golem-click-menu", true)) return;
		Player p = e.getPlayer();
		if (getConfig().getBoolean("golem-click-sneak", true) && !p.isSneaking()) return;
		if (!p.getInventory().getItemInMainHand().getType().isAir()) return;
		Room r = roomAt(g.getLocation());
		if (r == null) return;
		if (!p.hasPermission("coppersorter.use") && !isAdmin(p)) return;
		e.setCancelled(true);
		Menu m = new Menu();
		m.room = r;
		openStorage(p, m);
	}

	// ---------------------------------------------------------------- path stick, terminals, route preview

	@SuppressWarnings("deprecation")
	private boolean isPathStick(ItemStack it) {
		if (it == null || it.getType() != Material.STICK) return false;
		ItemMeta m = it.getItemMeta();
		return m != null && m.hasDisplayName() && STICK_NAME.equals(m.getDisplayName());
	}

	@SuppressWarnings("deprecation")
	private ItemStack makePathStick() {
		ItemStack it = new ItemStack(Material.STICK);
		ItemMeta m = it.getItemMeta();
		if (m != null) {
			m.setDisplayName(STICK_NAME);
			m.setLore(List.of("Right-click a block: add a stop to the route",
				"Left-click a stop: remove it",
				"Sneak + right-click: start a new route",
				"Sneak + left-click: change direction (both / forward / reverse)"));
			it.setItemMeta(m);
		}
		return it;
	}

	private static String dirName(int d) { return d == 1 ? "forward only" : d == 2 ? "reverse only" : "both ways"; }

	@EventHandler
	public void onInteract(PlayerInteractEvent e) {
		if (e.getHand() != EquipmentSlot.HAND) return;
		Player p = e.getPlayer();
		ItemStack item = p.getInventory().getItemInMainHand();
		Action act = e.getAction();

		if (!isPathStick(item)) {
			if (act == Action.RIGHT_CLICK_BLOCK && e.getClickedBlock() != null && !p.isSneaking()) {
				Pos pos = new Pos(e.getClickedBlock().getX(), e.getClickedBlock().getY(), e.getClickedBlock().getZ());
				for (Room r : rooms.values()) {
					if (!r.terminals.contains(pos) || !r.hasRoom() || !e.getClickedBlock().getWorld().getName().equals(r.worldName)) continue;
					if (!p.hasPermission("coppersorter.use") && !isAdmin(p)) return;
					e.setCancelled(true);
					Menu m = new Menu();
					m.room = r;
					openStorage(p, m);
					return;
				}
			}
			return;
		}
		if (!isAdmin(p)) return;
		e.setCancelled(true);
		boolean sneak = p.isSneaking();
		boolean right = act == Action.RIGHT_CLICK_BLOCK || act == Action.RIGHT_CLICK_AIR;
		boolean left = act == Action.LEFT_CLICK_BLOCK || act == Action.LEFT_CLICK_AIR;
		if (!right && !left) return;

		if (sneak && right) {
			Route r = newRoute(p);
			p.sendMessage("[CopperSorter] New route '" + r.name + "' started. Right-click blocks to add stops.");
			return;
		}
		if (sneak) {
			Route r = routes.get(currentRoute.get(p.getUniqueId()));
			if (r == null) { p.sendMessage("[CopperSorter] No current route. Sneak + right-click to start one."); return; }
			r.dir = (r.dir + 1) % 3;
			markDirty();
			p.sendMessage("[CopperSorter] Route '" + r.name + "' is now: " + dirName(r.dir)
				+ (r.dir == 1 ? " (in the order you marked the stops)" : r.dir == 2 ? " (from the last stop back to the first)" : "") + ".");
			return;
		}
		if (e.getClickedBlock() == null) return;
		org.bukkit.block.Block above = e.getClickedBlock().getRelative(BlockFace.UP);
		Pos pos = new Pos(above.getX(), above.getY(), above.getZ());
		if (right) {
			Route r = routes.get(currentRoute.get(p.getUniqueId()));
			if (r == null) r = newRoute(p);
			if (!r.world.equals(p.getWorld().getName())) { p.sendMessage("[CopperSorter] This route is in another world. Start a new one (sneak + right-click)."); return; }
			if (!r.points.isEmpty() && r.points.get(r.points.size() - 1).equals(pos)) return;
			if (!r.points.isEmpty()) {
				Pos prev = r.points.get(r.points.size() - 1);
				double d = Math.sqrt(Math.pow(prev.x() - pos.x(), 2) + Math.pow(prev.y() - pos.y(), 2) + Math.pow(prev.z() - pos.z(), 2));
				if (d > 20) p.sendMessage("[CopperSorter] Warning: that stop is " + (int) d + " blocks from the last one. Golems plan about 16-20 blocks at a time, so add stops closer together.");
			}
			r.points.add(pos);
			markDirty();
			p.sendMessage("[CopperSorter] Stop " + r.points.size() + " added to '" + r.name + "' (" + dirName(r.dir) + ").");
		} else {
			for (Route r : routes.values()) {
				if (r.points.remove(pos)) { markDirty(); p.sendMessage("[CopperSorter] Stop removed from '" + r.name + "'."); return; }
			}
		}
	}

	private Route newRoute(Player p) {
		int n = 1;
		while (routes.containsKey("route-" + n)) n++;
		Route r = new Route("route-" + n, p.getWorld().getName());
		routes.put(r.name, r);
		currentRoute.put(p.getUniqueId(), r.name);
		markDirty();
		return r;
	}

	private void showRoutes() {
		if (routes.isEmpty()) return;
		for (Player p : Bukkit.getOnlinePlayers()) {
			if (!routeShow.contains(p.getUniqueId()) && !isPathStick(p.getInventory().getItemInMainHand())) continue;
			World w = p.getWorld();
			int budget = 250;
			for (Route r : routes.values()) {
				if (!r.world.equals(w.getName())) continue;
				Location prev = null;
				for (Pos pt : r.points) {
					Location l = new Location(w, pt.x() + 0.5, pt.y() + 0.3, pt.z() + 0.5);
					if (l.distanceSquared(p.getLocation()) > 80 * 80) { prev = l; continue; }
					try {
						p.spawnParticle(Particle.HAPPY_VILLAGER, l, 3, 0.15, 0.15, 0.15, 0);
						if (prev != null && budget > 0) {
							double dist = prev.distance(l);
							int steps = (int) Math.min(40, dist * 1.5);
							for (int i = 1; i < steps && budget-- > 0; i++) {
								double t = i / (double) steps;
								p.spawnParticle(Particle.END_ROD, prev.clone().add(l.clone().subtract(prev).toVector().multiply(t)), 1, 0, 0, 0, 0);
							}
						}
					} catch (Throwable ignored) { }
					prev = l;
				}
			}
		}
	}

	@EventHandler
	public void onEntitiesLoad(EntitiesLoadEvent e) {
		for (Entity en : e.getEntities()) {
			if (en instanceof CopperGolem g && g.getScoreboardTags().contains("coppersorter_trip")) {
				boolean live = false;
				for (Room r : rooms.values()) if (r.onTrip(g.getUniqueId())) live = true;
				if (!live) { g.setInvulnerable(false); g.removeScoreboardTag("coppersorter_trip"); }
			}
		}
	}

	// ---------------------------------------------------------------- tab completion

	@Override
	public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
		List<String> out = new ArrayList<>();
		if (a.length == 1) {
			for (String x : List.of("find", "get", "menu", "pathstick", "route", "terminal", "outpost", "pull", "restock", "surplus", "compress", "smelt", "smeltfuel", "furnace", "craft", "autocraft", "craftingtable", "deposit", "output", "history", "settings", "set", "reset", "dedicated", "nevermove", "flagged", "category", "override", "chest", "status", "stats", "log", "watch", "unwatch", "watchlist", "setcorner1", "setcorner2", "sethome", "rooms",
				"deleteroom", "adopt", "forget", "pause", "resume", "reload", "backup"))
				if (x.startsWith(a[0].toLowerCase())) out.add(x);
		} else if (a.length == 2) {
			String sub = a[0].toLowerCase();
			if (sub.equals("find") || sub.equals("get")) {
				Set<Material> seen = new TreeSet<>();
				for (Room r : rooms.values()) seen.addAll(r.totals().keySet());
				for (Material m : seen) if (m.name().toLowerCase().startsWith(a[1].toLowerCase())) out.add(m.name().toLowerCase());
			} else if (List.of("pull", "compress", "smelt", "restock").contains(sub)) {
				out.addAll(List.of("add", "remove", "list"));
			} else if (sub.equals("route")) {
				out.addAll(List.of("list", "show", "delete", "dir"));
			} else if (sub.equals("outpost")) {
				out.addAll(List.of("add", "delete", "allow", "deny", "keep", "list"));
			} else if (sub.equals("surplus")) {
				out.addAll(List.of("chest", "limit", "remove", "clear", "list"));
			} else if (sub.equals("terminal") || sub.equals("furnace")) {
				out.addAll(List.of("add", "remove"));
			} else if (sub.equals("autocraft")) {
				out.addAll(List.of("add", "remove", "list"));
			} else if (sub.equals("set") || sub.equals("reset")) {
				for (String k : DEFS.keySet()) if (k.startsWith(a[1].toLowerCase())) out.add(k);
			} else if (List.of("dedicated", "nevermove", "flagged").contains(sub)) {
				out.addAll(List.of("add", "remove", "list"));
			} else if (sub.equals("chest")) {
				out.addAll(List.of("keep", "input", "first", "assign", "clear"));
			} else if (sub.equals("category")) {
				out.add("list");
				out.addAll(allCategories);
			} else if (sub.equals("override")) {
				out.addAll(List.of("list", "remove"));
			} else if (sub.equals("watch") || sub.equals("unwatch")) {
				for (Material m : Material.values()) if (m.isItem() && m.name().toLowerCase().startsWith(a[1].toLowerCase())) out.add(m.name().toLowerCase());
			} else if (List.of("setcorner1", "setcorner2", "sethome", "deleteroom", "status", "adopt", "forget").contains(sub)) {
				for (String n : rooms.keySet()) if (n.startsWith(a[1].toLowerCase())) out.add(n);
			}
		}
		if (a.length == 3 && a[0].equalsIgnoreCase("set")) {
			Def d = DEFS.get(a[1].toLowerCase());
			if (d != null && d.options() != null) out.addAll(d.options());
			else if (d != null && d.type().equals("bool")) out.addAll(List.of("true", "false"));
		}
		if (a.length == 3 && a[0].equalsIgnoreCase("chest") && a[1].equalsIgnoreCase("assign")) out.addAll(allCategories);
		if (a.length == 3 && a[0].equalsIgnoreCase("override")) out.addAll(allCategories);
		return out.size() > 50 ? out.subList(0, 50) : out;
	}
}
