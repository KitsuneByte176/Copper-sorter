package dev.coppersorter;

import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.List;
import java.util.Set;

/** Decides which category an item belongs to. Material-name logic so it survives version changes. */
final class Categorizer {
	private Categorizer() {}

	static final List<String> BUILTIN = List.of(
		"ores", "food", "tools", "weapons", "armor", "wood", "redstone", "building", "misc", "review",
		"wool", "concrete", "terracotta", "glass", "dyes", "books", "enchanted", "damaged");

	private static final Set<String> REDSTONE = Set.of(
		"REDSTONE", "REDSTONE_BLOCK", "REDSTONE_TORCH", "REPEATER", "COMPARATOR", "PISTON", "STICKY_PISTON",
		"OBSERVER", "HOPPER", "DROPPER", "DISPENSER", "LEVER", "TNT", "TARGET", "DAYLIGHT_DETECTOR",
		"SCULK_SENSOR", "CALIBRATED_SCULK_SENSOR", "TRIPWIRE_HOOK", "LIGHTNING_ROD", "SLIME_BLOCK",
		"HONEY_BLOCK", "NOTE_BLOCK", "RAIL", "POWERED_RAIL", "DETECTOR_RAIL", "ACTIVATOR_RAIL",
		"CRAFTER", "BELL");

	private static final Set<String> ORE_EXTRAS = Set.of(
		"DIAMOND", "EMERALD", "COAL", "CHARCOAL", "LAPIS_LAZULI", "QUARTZ", "AMETHYST_SHARD",
		"NETHERITE_SCRAP", "ANCIENT_DEBRIS", "GOLD_NUGGET", "IRON_NUGGET", "COPPER_NUGGET",
		"IRON_BLOCK", "GOLD_BLOCK", "DIAMOND_BLOCK", "EMERALD_BLOCK", "LAPIS_BLOCK", "COAL_BLOCK",
		"NETHERITE_BLOCK", "AMETHYST_BLOCK");

	static String of(ItemStack stack, CopperSorterPlugin plugin) {
		if (isFlagged(stack, plugin)) return "review";
		Material m = stack.getType();
		String forced = plugin.overrideOf(m);
		if (forced != null) return forced;
		if (isDamaged(stack, plugin)) return "damaged";
		String ench = enchantedCategory(stack, plugin);
		if (ench != null) return ench;
		String custom = plugin.customCategoryOf(m);
		if (custom != null) return custom;
		if (plugin.getConfig().getBoolean("sort-colors", true)) {
			String fam = colorFamily(m);
			if (fam != null) return fam;
		}
		return builtin(m);
	}

	static String colorFamily(Material m) {
		String n = m.name();
		if (n.endsWith("_WOOL") || n.endsWith("_CARPET")) return "wool";
		if (n.endsWith("_CONCRETE") || n.endsWith("_CONCRETE_POWDER")) return "concrete";
		if (n.endsWith("TERRACOTTA")) return "terracotta";
		if (n.equals("GLASS") || n.endsWith("_GLASS") || n.equals("GLASS_PANE") || n.endsWith("_GLASS_PANE")) return "glass";
		if (n.endsWith("_DYE")) return "dyes";
		return null;
	}

	static boolean hasEnchants(ItemStack s) {
		if (!s.getEnchantments().isEmpty()) return true;
		ItemMeta meta = s.getItemMeta();
		return meta instanceof EnchantmentStorageMeta esm && esm.hasStoredEnchants();
	}

	private static String enchantedCategory(ItemStack s, CopperSorterPlugin plugin) {
		if (!hasEnchants(s)) return null;
		String mode = plugin.getConfig().getString("enchanted-items", "separate").toLowerCase();
		if (mode.equals("normal")) return null;
		return s.getType() == Material.ENCHANTED_BOOK ? "books" : "enchanted";
	}

	static boolean isDamaged(ItemStack s, CopperSorterPlugin plugin) {
		int th = plugin.getConfig().getInt("damaged-threshold", 40);
		if (th <= 0) return false;
		int max = s.getType().getMaxDurability();
		if (max <= 0) return false;
		ItemMeta meta = s.getItemMeta();
		if (!(meta instanceof org.bukkit.inventory.meta.Damageable d) || !d.hasDamage()) return false;
		return (max - d.getDamage()) * 100.0 / max < th;
	}

	static String builtin(Material m) {
		String n = m.name();
		if (n.endsWith("_HELMET") || n.endsWith("_CHESTPLATE") || n.endsWith("_LEGGINGS") || n.endsWith("_BOOTS")
			|| n.endsWith("_HORSE_ARMOR") || n.equals("SHIELD") || n.equals("WOLF_ARMOR") || n.equals("ELYTRA")) return "armor";
		if (n.endsWith("_SWORD") || n.endsWith("_SPEAR") || n.equals("BOW") || n.equals("CROSSBOW")
			|| n.equals("TRIDENT") || n.equals("MACE") || n.endsWith("ARROW")) return "weapons";
		if (n.endsWith("_PICKAXE") || n.endsWith("_AXE") || n.endsWith("_SHOVEL") || n.endsWith("_HOE")
			|| n.equals("SHEARS") || n.equals("FISHING_ROD") || n.equals("FLINT_AND_STEEL") || n.equals("BRUSH")
			|| n.equals("SPYGLASS")) return "tools";
		if (m.isEdible()) return "food";
		if (n.endsWith("_LOG") || n.endsWith("_WOOD") || n.endsWith("_PLANKS") || n.endsWith("_STEM")
			|| n.endsWith("_HYPHAE") || n.endsWith("_SAPLING") || n.equals("STICK") || n.equals("BAMBOO_BLOCK")) return "wood";
		if (REDSTONE.contains(n) || n.endsWith("_BUTTON") || n.endsWith("_PRESSURE_PLATE")) return "redstone";
		if (n.endsWith("_ORE") || n.startsWith("RAW_") || n.endsWith("_INGOT") || ORE_EXTRAS.contains(n)) return "ores";
		if (m.isBlock()) return "building";
		return "misc";
	}

	@SuppressWarnings("deprecation")
	static boolean isFlagged(ItemStack stack, CopperSorterPlugin plugin) {
		Material m = stack.getType();
		if (m.name().endsWith("SHULKER_BOX")) return true;
		if (plugin.flaggedMaterials().contains(m)) return true;
		if (plugin.getConfig().getString("enchanted-items", "separate").equalsIgnoreCase("review") && hasEnchants(stack)) return true;
		if (plugin.getConfig().getBoolean("flag-custom-named", true)) {
			ItemMeta meta = stack.getItemMeta();
			if (meta != null && meta.hasDisplayName()) return true;
		}
		return false;
	}
}
