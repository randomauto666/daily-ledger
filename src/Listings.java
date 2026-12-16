package de.randomauto.multimodserver;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Zentrale Sammlung der AH-Angebote (Sofortkauf-Preise) für alle MULTIMOD-Spieler.
 *
 * Jeder Abruf von auctions/active hängt neue Angebote an data/listings/JJJJ-MM-TT.ndjson an
 * (Tag des ersten Auftauchens, UTC). Angebote werden dauerhaft behalten. Daraus entsteht
 * ah-listings.json mit Durchschnitt und Anzahl je Item – exakter Schlüssel (mit Verzauberungen)
 * und Stern-Schlüssel (…|*), Sterne-Stufen getrennt, gleiche Schlüssel wie AhPrices im Client.
 */
public final class Listings {
   static final String ACTIVE = "https://api.opsucht.net/auctions/active";

   private Listings() {
   }

   private static boolean dayFile(Path p) {
      return p.getFileName().toString().matches("\\d{4}-\\d{2}-\\d{2}\\.ndjson");
   }

   private static List<Path> files(Path dir) throws IOException {
      List<Path> out = new ArrayList<>();
      if (Files.isDirectory(dir)) {
         try (Stream<Path> s = Files.list(dir)) {
            s.filter(Listings::dayFile).sorted().forEach(out::add);
         }
      }
      return out;
   }

   /** Alle Zeilen; kaputte (halb geschriebene) werden übersprungen, doppelte uids nur einmal. */
   static Map<String, JsonObject> readAll(Path dir) throws IOException {
      Map<String, JsonObject> out = new HashMap<>();
      for (Path f : files(dir)) {
         for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            try {
               JsonObject o = JsonParser.parseString(line).getAsJsonObject();
               out.putIfAbsent(o.get("u").getAsString(), o);
            } catch (Exception e) {
               // unvollständige Zeile
            }
         }
      }
      return out;
   }

   private static Path file(Path dir, long at) {
      return dir.resolve(LocalDate.ofInstant(Instant.ofEpochMilli(at), ZoneOffset.UTC) + ".ndjson");
   }

   /** Eine Zeile aus einem Angebot der API, null wenn es keinen Sofortkauf-Preis hat. Gleiche uid-Regel wie im Client. */
   static JsonObject toRow(JsonObject a, long at) {
      double price = AhKeys.num(a, "instantBuyPrice");
      if (price <= 0 || !a.has("item") || !a.get("item").isJsonObject()) {
         return null;
      }
      JsonObject item = a.getAsJsonObject("item");
      if (!item.has("material")) {
         return null;
      }
      int amount = item.has("amount") && !item.get("amount").isJsonNull() ? Math.max(1, item.get("amount").getAsInt()) : 1;
      String[] keys = AhKeys.keys(item);
      String name = keys[1].substring(keys[1].indexOf('|') + 1, keys[1].lastIndexOf('|'));
      String uid = a.has("uid") && !a.get("uid").isJsonNull()
         ? a.get("uid").getAsString()
         : item.get("material").getAsString() + "|" + name + "|" + price + "|" + (a.has("seller") ? a.get("seller").getAsString() : "");
      JsonObject row = new JsonObject();
      row.addProperty("u", uid);
      row.addProperty("t", at);
      row.addProperty("x", keys[0]);
      row.addProperty("s", keys[1]);
      row.addProperty("p", Math.round(price / amount * 100.0) / 100.0);
      return row;
   }

   /** Holt die aktuellen Angebote und hängt alle noch unbekannten an. Gibt die Zahl neuer Angebote zurück. */
   static int collect(Path dir, long now) throws Exception {
      HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
      HttpResponse<byte[]> r = http.send(
         HttpRequest.newBuilder(URI.create(ACTIVE)).timeout(Duration.ofSeconds(60)).header("User-Agent", "daily-ledger").header("Accept-Encoding", "gzip").GET().build(),
         HttpResponse.BodyHandlers.ofByteArray()
      );
      if (r.statusCode() != 200) {
         throw new IOException("HTTP " + r.statusCode());
      }
      byte[] body = r.body();
      if (r.headers().firstValue("Content-Encoding").orElse("").contains("gzip")) {
         try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(body))) {
            body = in.readAllBytes();
         }
      }
      return merge(dir, JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonArray(), now);
   }

   static int merge(Path dir, JsonArray auctions, long now) throws IOException {
      Files.createDirectories(dir);
      Set<String> seen = new HashSet<>(readAll(dir).keySet());
      StringBuilder add = new StringBuilder();
      int n = 0;
      for (JsonElement el : auctions) {
         if (!el.isJsonObject()) {
            continue;
         }
         JsonObject row = toRow(el.getAsJsonObject(), now);
         if (row != null && seen.add(row.get("u").getAsString())) {
            add.append(row).append('\n');
            ++n;
         }
      }
      if (n > 0) {
         Files.writeString(file(dir, now), add.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      }
      return n;
   }

   /**
    * Startbestand aus dem Zwischenspeicher eines Clients (config/multimod/ah-prices.json, Version 2):
    * jedes Angebot unter seinem exakten Schlüssel, Tag = zuletzt gesehen.
    */
   static int seed(Path cache, Path dir) throws IOException {
      JsonObject root = JsonParser.parseString(Files.readString(cache, StandardCharsets.UTF_8)).getAsJsonObject();
      Set<String> seen = new HashSet<>(readAll(dir).keySet());
      Map<Path, StringBuilder> byFile = new TreeMap<>();
      int n = 0;
      for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("stats").entrySet()) {
         String key = e.getKey();
         if (key.endsWith("|*")) {
            continue;
         }
         int last = key.lastIndexOf('|');
         String star = key.substring(0, last) + "|*";
         JsonObject o = e.getValue().getAsJsonObject();
         if (!o.has("l")) {
            continue;
         }
         for (Map.Entry<String, JsonElement> l : o.getAsJsonObject("l").entrySet()) {
            JsonArray a = l.getValue().getAsJsonArray();
            if (!seen.add(l.getKey())) {
               continue;
            }
            long at = a.get(1).getAsLong();
            JsonObject row = new JsonObject();
            row.addProperty("u", l.getKey());
            row.addProperty("t", at);
            row.addProperty("x", key);
            row.addProperty("s", star);
            row.addProperty("p", Math.round(a.get(0).getAsDouble() * 100.0) / 100.0);
            byFile.computeIfAbsent(file(dir, at), k -> new StringBuilder()).append(row).append('\n');
            ++n;
         }
      }
      Files.createDirectories(dir);
      for (Map.Entry<Path, StringBuilder> f : byFile.entrySet()) {
         Files.writeString(f.getKey(), f.getValue().toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
      }
      return n;
   }

   /** ah-listings.json: Durchschnitt (ohne oberes/unteres Viertel) und Anzahl aller je gesehenen Angebote. */
   static String build(Path dir, Path outDir, long now) throws IOException {
      Map<String, List<Double>> by = new HashMap<>();
      Map<String, JsonObject> all = readAll(dir);
      for (JsonObject o : all.values()) {
         double p = o.get("p").getAsDouble();
         if (p <= 0) {
            continue;
         }
         by.computeIfAbsent(o.get("x").getAsString(), k -> new ArrayList<>()).add(p);
         by.computeIfAbsent(o.get("s").getAsString(), k -> new ArrayList<>()).add(p);
      }
      JsonObject items = new JsonObject();
      by.forEach((k, v) -> {
         JsonObject o = new JsonObject();
         o.addProperty("c", v.size());
         o.addProperty("avg", Math.round(AhStats.robustMean(v) * 100.0) / 100.0);
         items.add(k, o);
      });
      JsonObject root = new JsonObject();
      root.addProperty("generated", Instant.ofEpochMilli(now).toString());
      root.add("items", items);
      Files.createDirectories(outDir);
      Path target = outDir.resolve("ah-listings.json");
      Path tmp = target.resolveSibling("ah-listings.json.tmp");
      Files.writeString(tmp, root.toString(), StandardCharsets.UTF_8);
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      return all.size() + " Angebote, " + by.size() + " Schlüssel";
   }
}
