package de.randomauto.multimodserver;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Baut ah-stats.json (14 Tage, exakte Schlüssel) und ah-history.json (30 Tage, Stern-Schlüssel) im Format, das MULTIMOD liest. */
public final class AhStats {
   private static final ZoneId ZONE = ZoneId.of("Europe/Berlin");
   private static final long DAY = 86_400_000L;

   /** Ein Verkauf: Zeit (ms), exakter und Stern-Schlüssel, Stückpreis. */
   public record Sale(long at, String exact, String star, double unit) {
   }

   private AhStats() {
   }

   /** Erzeugt [ah-stats.json, ah-history.json] aus allen Verkäufen; ältere als 30 Tage werden ignoriert. */
   public static String[] build(Iterable<Sale> rows, long now) {

      Map<String, List<Double>> exact = new HashMap<>();
      Map<String, List<double[]>> star = new HashMap<>();
      for (Sale r : rows) {
         if (r.at() < now - 30 * DAY || r.at() > now) {
            continue;
         }
         if (r.at() >= now - 14 * DAY) {
            exact.computeIfAbsent(r.exact(), k -> new ArrayList<>()).add(r.unit());
         }
         star.computeIfAbsent(r.star(), k -> new ArrayList<>()).add(new double[]{r.at(), r.unit()});
      }

      JsonObject statsItems = new JsonObject();
      exact.forEach((k, v) -> {
         JsonObject o = new JsonObject();
         o.addProperty("c", v.size());
         o.addProperty("avg", round(robustMean(v)));
         statsItems.add(k, o);
      });
      JsonObject stats = new JsonObject();
      stats.addProperty("generated", Instant.ofEpochMilli(now).toString());
      stats.addProperty("days", 14);
      stats.add("items", statsItems);

      JsonObject histItems = new JsonObject();
      star.forEach((k, v) -> {
         TreeMap<Long, List<Double>> byDay = new TreeMap<>();
         List<Double> week = new ArrayList<>();
         List<Double> all = new ArrayList<>();
         for (double[] s : v) {
            long day = LocalDate.ofInstant(Instant.ofEpochMilli((long)s[0]), ZONE).atStartOfDay(ZONE).toEpochSecond();
            byDay.computeIfAbsent(day, d -> new ArrayList<>()).add(s[1]);
            all.add(s[1]);
            if (s[0] >= now - 7 * DAY) {
               week.add(s[1]);
            }
         }
         JsonArray d = new JsonArray();
         byDay.forEach((day, units) -> {
            JsonArray p = new JsonArray();
            p.add(day);
            p.add(round(median(units)));
            p.add(units.size());
            d.add(p);
         });
         JsonObject o = new JsonObject();
         o.addProperty("mv", round(robustMean(week.isEmpty() ? all : week)));
         o.addProperty("n", all.size());
         o.addProperty("w7", week.size());
         o.add("d", d);
         histItems.add(k, o);
      });
      JsonObject hist = new JsonObject();
      hist.addProperty("generated", Instant.ofEpochMilli(now).toString());
      hist.addProperty("days", 30);
      hist.add("items", histItems);

      return new String[]{stats.toString(), hist.toString()};
   }


   /** Gleiches Verfahren wie AhPrices.robustMean im Client: oberes und unteres Viertel abschneiden. */
   static double robustMean(List<Double> values) {
      if (values.isEmpty()) {
         return 0;
      }
      List<Double> v = new ArrayList<>(values);
      v.sort(Double::compare);
      int cut = v.size() >= 4 ? v.size() / 4 : 0;
      double sum = 0;
      int n = 0;
      for (int i = cut; i < v.size() - cut; ++i) {
         sum += v.get(i);
         ++n;
      }
      return n == 0 ? v.get(v.size() / 2) : sum / n;
   }

   static double median(List<Double> values) {
      List<Double> v = new ArrayList<>(values);
      v.sort(Double::compare);
      int m = v.size() / 2;
      return v.size() % 2 == 1 ? v.get(m) : (v.get(m - 1) + v.get(m)) / 2.0;
   }

   private static double round(double d) {
      return Math.round(d * 100.0) / 100.0;
   }
}
