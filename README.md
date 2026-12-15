[Hybrid preview, Windows setup and verification](HYBRID.md)

# HFT Exchange Lab — phase 1
Paper exchange, no real broker or funds. Java 21, no external dependencies. Run Docker build and docker run -p 8080:8080, or javac -d out src/*.java then java -cp out Main from repo root.
 
```mermaid
flowchart TD
 UI --> HTTP --> Risk --> Router --> Shard
 Shard --> Book --> Report --> UI
```
Four single-writer shards, bounded 256-task queues, TreeMap price levels, LinkedHashMap FIFO and HashMap order index. Integer price ticks. LIMIT, MARKET, IOC, FOK. Maker price execution. UI shows measured elapsed stage times after completion, not streaming. State is shared and ephemeral. No authentication, cancel/modify, journal, Disruptor, Angular, strategies, persistent OMS, or benchmark yet. These are future phases; no throughput claim. Render free Docker profile, no paid services required. Public demo only.
