package dev.coppersorter;

import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.Repairable;

import java.util.*;

/** Helpers to tell exact item versions apart (an enchanted book is not "a book", a Sharpness V sword is not "a sword"). */
final class Variants {
	private Variants() {}

	private static final List<String> COLORS = List.of("WHITE", "ORANGE", "MAGENTA", "LIGHT_BLUE", "YELLOW", "LIME", "PINK",
		"GRAY", "LIGHT_GRAY", "CYAN", "PURPLE", "BLUE", "BROWN", "GREEN", "RED", "BLACK");

	/** One of an item with durability and anvil cost reset, so a worn and a new copy count as the same version. */
	static ItemStack normalize(ItemStack s) {
		ItemStack c = new ItemStack(s);   // plain copy, so equal items always have equal hash codes
		c.setAmount(1);
		ItemMeta m = c.getItemMeta();
		if (m != null) {
			if (m instanceof Damageable d) d.setDamage(0);
			if (m instanceof Repairable r) r.setRepairCost(0);
			c.setItemMeta(m);
		}
		return c;
	}

	static boolean matches(ItemStack stack, ItemStack key) {
		return stack != null && stack.getType() == key.getType() && normalize(stack).equals(key);
	}

	static Map<Enchantment, Integer> enchants(ItemStack s) {
		ItemMeta m = s.getItemMeta();
		if (m instanceof EnchantmentStorageMeta esm && esm.hasStoredEnchants()) return esm.getStoredEnchants();
		return s.getEnchantments();
	}

	private static String pretty(String raw) {
		String[] parts = raw.toLowerCase().split("_");
		StringBuilder sb = new StringBuilder();
		for (String p : parts) {
			if (p.isEmpty()) continue;
			if (sb.length() > 0) sb.append(' ');
			sb.append(Character.toUpperCase(p.charAt(0))).append(p.substring(1));
		}
		return sb.toString();
	}

	private static String roman(int n) {
		String[] r = {"", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X"};
		return n >= 0 && n < r.length ? r[n] : String.valueOf(n);
	}

	/** "Sharpness V", "Unbreaking III", sorted. */
	static List<String> enchantLines(ItemStack s) {
		List<String> out = new ArrayList<>();
		for (Map.Entry<Enchantment, Integer> e : enchants(s).entrySet()) {
			out.add(pretty(e.getKey().getKey().getKey()) + " " + roman(e.getValue()));
		}
		Collections.sort(out);
		return out;
	}

	@SuppressWarnings("deprecation")
	private static String customName(ItemStack s) {
		ItemMeta m = s.getItemMeta();
		return m != null && m.hasDisplayName() ? m.getDisplayName() : null;
	}

	static String describe(ItemStack key) {
		StringBuilder sb = new StringBuilder(pretty(key.getType().name()));
		List<String> en = enchantLines(key);
		if (!en.isEmpty()) sb.append(" (").append(String.join(", ", en)).append(")");
		String cn = customName(key);
		if (cn != null) sb.append(" named \"").append(cn).append("\"");
		return sb.toString();
	}

	/** Lowercase text the menu search looks through. */
	static String searchText(ItemStack key) {
		String cn = customName(key);
		return (key.getType().name().toLowerCase().replace('_', ' ') + " " + String.join(" ", enchantLines(key)).toLowerCase()
			+ (cn == null ? "" : " " + cn.toLowerCase())).replace("_", " ");
	}

	/** Stable text id for favorites. */
	static String key(ItemStack key) {
		List<String> raw = new ArrayList<>();
		for (Map.Entry<Enchantment, Integer> e : enchants(key).entrySet()) raw.add(e.getKey().getKey().getKey() + ":" + e.getValue());
		Collections.sort(raw);
		String cn = customName(key);
		return key.getType().name() + "|" + String.join(",", raw) + "|" + (cn == null ? "" : cn);
	}

	static String sortName(ItemStack key) { return key.getType().name() + " " + String.join(",", enchantLines(key)); }

	/** Order inside a chest: same kind together, colors in rainbow order, enchantments alphabetical. */
	static String sortKey(ItemStack s) {
		String n = s.getType().name();
		for (int i = 0; i < COLORS.size(); i++) {
			String c = COLORS.get(i) + "_";
			if (n.startsWith(c)) return n.substring(c.length()) + "|" + String.format("%02d", i);
		}
		return n + "|" + String.join(",", enchantLines(s));
	}
}
