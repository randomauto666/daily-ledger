package de.randomauto.multimodserver;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Preis-Schlüssel eines AH-Items, identisch zu AhPrices im Client. Nur Gson, damit auch der Ledger ihn nutzt. */
public final class AhKeys {
   private static final Pattern FORMAT = Pattern.compile("(?i)§[0-9A-FK-OR]");
   private static final Pattern STARRED = Pattern.compile(".*\\d+/\\d+★$");

   private AhKeys() {
   }

   /** [exakter Schlüssel, Stern-Schlüssel] – identisch zu AhPrices.update im Client. */
   static String[] keys(JsonObject item) {
      String material = item.get("material").getAsString();
      String name = item.has("displayName") && !item.get("displayName").isJsonNull() ? clean(item.get("displayName").getAsString()) : "";
      List<String> lore = new ArrayList<>();
      if (item.has("lore") && item.get("lore").isJsonArray()) {
         for (JsonElement e : item.getAsJsonArray("lore")) {
            if (e.isJsonPrimitive()) {
               lore.add(e.getAsString());
            }
         }
      }
      name = withStars(name, lore);
      Map<String, Integer> ench = new TreeMap<>();
      if (item.has("enchantments") && item.get("enchantments").isJsonObject()) {
         for (Map.Entry<String, JsonElement> e : item.getAsJsonObject("enchantments").entrySet()) {
            ench.put(e.getKey(), e.getValue().getAsInt());
         }
      }
      return new String[]{material + "|" + name + "|" + ench, material + "|" + name + "|*"};
   }

   static String clean(String s) {
      return s == null ? "" : FORMAT.matcher(s).replaceAll("").trim();
   }

   static String withStars(String name, List<String> lore) {
      if (name == null || name.isEmpty() || STARRED.matcher(name).matches() || lore == null) {
         return name == null ? "" : name;
      }
      for (String raw : lore) {
         String line = clean(raw);
         boolean labelled = line.contains("Zustand") || line.contains("Seltenheit");
         int full = 0;
         int run = 0;
         for (int i = 0; i <= line.length(); ++i) {
            char c = i < line.length() ? line.charAt(i) : ' ';
            boolean f = "★✯✪✭✮⭐✦".indexOf(c) >= 0;
            boolean e = "☆✩✰✧".indexOf(c) >= 0;
            if (!f && !e) {
               if (run >= 3 || labelled && run >= 1) {
                  return name + " " + full + "/" + run + "★";
               }
               full = 0;
               run = 0;
            } else {
               ++run;
               if (f) {
                  ++full;
               }
            }
         }
      }
      return name;
   }

   static double num(JsonObject o, String k) {
      try {
         return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsDouble() : 0;
      } catch (Exception e) {
         return 0;
      }
   }
}
