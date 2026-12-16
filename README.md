# daily-ledger

Notizen zu abgeschlossenen Auktionen.

- `data/sales/JJJJ-MM-TT.ndjson`: eine Zeile je Verkauf (UTC-Tag)
- `data/listings/JJJJ-MM-TT.ndjson`: eine Zeile je Angebot (Tag des ersten Auftauchens, UTC)
- Branch `out`: `ah-stats.json`, `ah-history.json` und `ah-listings.json`, alle 10 Minuten neu, aus allen je gesammelten Daten
