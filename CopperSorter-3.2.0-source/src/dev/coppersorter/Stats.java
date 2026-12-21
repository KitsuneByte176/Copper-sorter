package dev.coppersorter;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.util.Map;
import java.util.TreeMap;

/** Simple counters: items moved in total, per category, per golem and per day. */
final class Stats {
	long total;
	final Map<String, Long> perCategory = new TreeMap<>();
	final Map<String, Long> perGolem = new TreeMap<>();
	final Map<String, Long> perDay = new TreeMap<>();

	void record(String cat, String golem, int n) {
		total += n;
		perCategory.merge(cat, (long) n, Long::sum);
		perGolem.merge(golem, (long) n, Long::sum);
		perDay.merge(LocalDate.now().toString(), (long) n, Long::sum);
	}

	long today() { return perDay.getOrDefault(LocalDate.now().toString(), 0L); }

	void load(File f) {
		if (!f.exists()) return;
		YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
		total = y.getLong("total");
		read(y.getConfigurationSection("categories"), perCategory);
		read(y.getConfigurationSection("golems"), perGolem);
		read(y.getConfigurationSection("days"), perDay);
	}

	private static void read(ConfigurationSection s, Map<String, Long> into) {
		if (s == null) return;
		for (String k : s.getKeys(false)) into.put(k, s.getLong(k));
	}

	void save(File f) {
		while (perDay.size() > 30) perDay.remove(perDay.keySet().iterator().next());
		YamlConfiguration y = new YamlConfiguration();
		y.set("total", total);
		perCategory.forEach((k, v) -> y.set("categories." + k, v));
		perGolem.forEach((k, v) -> y.set("golems." + k, v));
		perDay.forEach((k, v) -> y.set("days." + k, v));
		try { y.save(f); } catch (IOException ignored) { }
	}
}
