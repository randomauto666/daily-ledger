package de.randomauto.multimodserver;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * AH-Preise ohne eigenen Server: läuft als GitHub Action und braucht nur Gson.
 *
 * <pre>
 * collect &lt;salesDir&gt; &lt;sekunden&gt;   Auktions-Stream mithören, Verkäufe nach salesDir/JJJJ-MM-TT.ndjson (UTC) anhängen
 * build   &lt;salesDir&gt; &lt;outDir&gt; [listingsDir]  ah-stats.json, ah-history.json (alle Verkäufe) und ah-listings.json (alle Angebote)
 * listings &lt;listingsDir&gt;           aktuelle Angebote abrufen und neue dauerhaft anhängen
 * seed    &lt;ah-prices.json&gt; &lt;listingsDir&gt;  Startbestand aus dem Zwischenspeicher eines Clients
 * </pre>
 *
 * Eine Zeile je Verkauf: {"u": Auktions-ID, "t": ms, "x": exakter Schlüssel, "s": Stern-Schlüssel, "p": Stückpreis, "a": Menge}.
 */
public final class Ledger {
   static final String STREAM = "https://api.opsucht.net/auctions/stream";
   private static final long DAY = 86_400_000L;

   private final Path salesDir;
   private final Set<String> seen = new HashSet<>();
   private int stored;

   Ledger(Path salesDir) {
      this.salesDir = salesDir;
   }

   public static void main(String[] args) throws Exception {
      if (args.length == 3 && args[0].equals("collect")) {
         Ledger l = new Ledger(Path.of(args[1]));
         l.collect(Long.parseLong(args[2]) * 1000L);
      } else if (args.length == 3 && args[0].equals("build")) {
         System.out.println(build(Path.of(args[1]), Path.of(args[2]), System.currentTimeMillis()));
      } else if (args.length == 4 && args[0].equals("build")) {
         long now = System.currentTimeMillis();
         System.out.println(build(Path.of(args[1]), Path.of(args[2]), now));
         System.out.println(Listings.build(Path.of(args[3]), Path.of(args[2]), now));
      } else if (args.length == 2 && args[0].equals("listings")) {
         System.out.println(Listings.collect(Path.of(args[1]), System.currentTimeMillis()) + " neue Angebote");
      } else if (args.length == 3 && args[0].equals("seed")) {
         System.out.println(Listings.seed(Path.of(args[1]), Path.of(args[2])) + " Angebote übernommen");
      } else {
         System.err.println("Aufruf: Ledger collect <salesDir> <sekunden> | build <salesDir> <outDir> [listingsDir] | listings <listingsDir> | seed <ah-prices.json> <listingsDir>");
         System.exit(2);
      }
   }

   // ------------------------------------------------------------------ Mitschnitt

   /** Merkt sich die Auktionen von heute und gestern, damit ein neuer Lauf nichts doppelt schreibt. */
   void loadSeen(long now) throws IOException {
      for (int d = 0; d <= 1; ++d) {
         seen.addAll(read(file(now - d * DAY)).keySet());
      }
   }

   /** Für Tests: wie ein frisch gestarteter Lauf. */
   JsonObject onEventAfterLoad(String event, String data, long at) throws IOException {
      loadSeen(at);
      return onEvent(event, data, at);
   }

   void collect(long millis) throws Exception {
      Files.createDirectories(salesDir);
      long now = System.currentTimeMillis();
      loadSeen(now);
      long end = now + millis;
      Thread stop = new Thread(() -> {
         try {
            Thread.sleep(Math.max(0, end - System.currentTimeMillis()));
         } catch (InterruptedException e) {
            return;
         }
         log("Laufzeit vorbei, " + stored + " Verkäufe gespeichert");
         Runtime.getRuntime().halt(0);
      }, "ledger-stop");
      stop.setDaemon(true);
      stop.start();

      HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
      long backoff = 2;
      while (System.currentTimeMillis() < end) {
         try {
            HttpResponse<InputStream> r = http.send(HttpRequest.newBuilder(URI.create(STREAM)).header("User-Agent", "daily-ledger").header("Accept", "text/event-stream").GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            if (r.statusCode() != 200) {
               r.body().close();
               throw new IOException("HTTP " + r.statusCode());
            }
            log("Stream verbunden");
            backoff = 2;
            try (BufferedReader in = new BufferedReader(new InputStreamReader(r.body(), StandardCharsets.UTF_8))) {
               String event = "";
               StringBuilder data = new StringBuilder();
               String line;
               while ((line = in.readLine()) != null) {
                  if (line.startsWith("event:")) {
                     event = line.substring(6).trim();
                  } else if (line.startsWith("data:")) {
                     data.append(line.substring(5).trim());
                  } else if (line.isEmpty()) {
                     if (!event.isEmpty()) {
                        onEvent(event, data.toString(), System.currentTimeMillis());
                     }
                     event = "";
                     data.setLength(0);
                  }
               }
            }
            log("Stream beendet");
         } catch (Exception e) {
            log("Stream-Fehler: " + e);
         }
         Thread.sleep(backoff * 1000L);
         backoff = Math.min(60, backoff * 2);
      }
   }

   /** Verarbeitet ein Ereignis; gibt die gespeicherte Zeile zurück oder null. */
   synchronized JsonObject onEvent(String event, String data, long at) {
      if (!event.equals("auction.sold") && !event.equals("auction.instant_bought")) {
         return null;
      }
      try {
         JsonObject row = toRow(event, JsonParser.parseString(data).getAsJsonObject(), at);
         if (row == null || !seen.add(row.get("u").getAsString())) {
            return null;
         }
         Files.writeString(file(at), row + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
         ++stored;
         return row;
      } catch (Exception e) {
         log("Ereignis " + event + " nicht lesbar: " + e);
         return null;
      }
   }

   /** Gleiche Regeln wie AhCollector.onSale auf dem MULTIMOD-Server. */
   static JsonObject toRow(String event, JsonObject a, long at) {
      boolean instant = "auction.instant_bought".equals(event);
      double price = AhKeys.num(a, "currentBid");
      if (instant && price <= 0) {
         price = AhKeys.num(a, "instantBuyPrice");
      }
      boolean hasBidder = a.has("highestBidder") && !a.get("highestBidder").isJsonNull();
      if (price <= 0 || !instant && !hasBidder || !a.has("uid") || !a.has("item") || !a.get("item").isJsonObject()) {
         return null;
      }
      JsonObject item = a.getAsJsonObject("item");
      if (!item.has("material")) {
         return null;
      }
      int amount = item.has("amount") && !item.get("amount").isJsonNull() ? Math.max(1, item.get("amount").getAsInt()) : 1;
      String[] keys = AhKeys.keys(item);
      JsonObject row = new JsonObject();
      row.addProperty("u", a.get("uid").getAsString());
      row.addProperty("t", at);
      row.addProperty("x", keys[0]);
      row.addProperty("s", keys[1]);
      row.addProperty("p", Math.round(price / amount * 100.0) / 100.0);
      row.addProperty("a", amount);
      return row;
   }

   private Path file(long at) {
      return salesDir.resolve(LocalDate.ofInstant(Instant.ofEpochMilli(at), ZoneOffset.UTC) + ".ndjson");
   }

   // ------------------------------------------------------------------ Auswertung

   /** Liest eine Tagesdatei; kaputte Zeilen (z. B. halb geschrieben) werden übersprungen. */
   static Map<String, AhStats.Sale> read(Path f) throws IOException {
      Map<String, AhStats.Sale> out = new LinkedHashMap<>();
      if (!Files.exists(f)) {
         return out;
      }
      for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
         try {
            JsonObject o = JsonParser.parseString(line).getAsJsonObject();
            out.putIfAbsent(o.get("u").getAsString(), new AhStats.Sale(o.get("t").getAsLong(), o.get("x").getAsString(), o.get("s").getAsString(), o.get("p").getAsDouble()));
         } catch (Exception e) {
            // unvollständige oder fremde Zeile
         }
      }
      return out;
   }

   static String build(Path salesDir, Path outDir, long now) throws IOException {
      Map<String, AhStats.Sale> all = new LinkedHashMap<>();
      List<Path> files = new ArrayList<>();
      if (Files.isDirectory(salesDir)) {
         try (Stream<Path> s = Files.list(salesDir)) {
            s.filter(p -> p.getFileName().toString().matches("\\d{4}-\\d{2}-\\d{2}\\.ndjson"))
               .sorted()
               .forEach(files::add);
         }
      }
      for (Path f : files) {
         read(f).forEach(all::putIfAbsent);
      }
      String[] out = AhStats.build(all.values(), now);
      Files.createDirectories(outDir);
      write(outDir.resolve("ah-stats.json"), out[0]);
      write(outDir.resolve("ah-history.json"), out[1]);
      long last = all.values().stream().mapToLong(AhStats.Sale::at).max().orElse(0);
      return files.size() + " Tagesdateien, " + all.size() + " Verkäufe, letzter " + (last == 0 ? "-" : Instant.ofEpochMilli(last));
   }

   private static void write(Path target, String content) throws IOException {
      Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
      Files.writeString(tmp, content, StandardCharsets.UTF_8);
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
   }

   private static void log(String msg) {
      System.out.println(Instant.now() + " " + msg);
   }
}
