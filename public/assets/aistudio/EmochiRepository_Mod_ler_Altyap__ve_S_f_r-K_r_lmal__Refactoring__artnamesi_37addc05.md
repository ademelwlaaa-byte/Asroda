# 🏗️ EMOCHI (ASRODA) — `EmochiRepository.kt` MODÜLER ALTYAPI & SIFIR-KIRILMALI REFACTORING ŞARTNAMESİ

> **🎯 AMAÇ:**
> `app/src/main/java/com/example/data/repository/EmochiRepository.kt` monolitini, uygulamanın davranışını **%0 değiştirerek** (saf yapısal refactoring) sorumluluklarına göre ayrılmış, bakımı kolay, test edilebilir ve çakışmasız **5 temiz koordinatör** yapısına ayırmak; `EmochiRepository.kt` sınıfını ise mevcut tüm çağıranlarla %100 uyumlu bir **Cephe (Facade)** katmanına dönüştürmek.
>
> **📌 ÖNEMLİ İLKE:** Herhangi bir dosya için yapay satır sayısı limiti veya kota zorunluluğu **yoktur**. Tek ölçüt; her modülün kendi sorumluluğunu doğru, temiz, okunaklı ve hiçbir özelliği bozmadan eksiksiz üstlenmesidir.

---

## 1. Kırmızı Çizgiler (Sıfır Kırılma Kuralları)

1. **Hiçbir Dış Çağıranı Bozma:**
   - `EmochiRepository` sınıfının mevcut tüm `public` ve `internal` metod imzaları, constructor parametreleri, `companion object` yardımcıları (`cleanEmotionTags`, `sanitizeModelName`, `resolveUtilityModel`, `activeBotId`, `isBotPublishable`, `evaluateCharacterSignificance`, `calculateCastMemberDifficultyMultiplier`, `determineEffectiveRoleMultiplier`, `detectSmallModelCandidates`, `parseDetectedSmallModels`, `calculateClampedDelta` vb.) ve iç içe `data class` tipleri (`ProviderTestResult`, `MemoryRankingWeights`, `MemoryCommitSummary`, `MemoryConsolidationReport`, `SensitiveTriggerEvaluation`, `StoryTimeAdvanceResult` vb.) **aynı paket ve aynı adla erişilebilir** kalmalıdır.
   - Taşınan veri sınıfları veya tipler için mevcut importları korumak adına gerekirse `typealias` kullanılmalıdır.
2. **Sıfır Davranış Değişikliği:**
   - Bu görevde iş mantığı, AI prompt metinleri, Room veritabanı şeması, API akışları veya UI katmanı değiştirilmez; yalnızca kod temiz sorumluluk sınırlarına ayrılır.
3. **Adım Adım Doğrulama:**
   - Her bir faz (koordinatör ayrımı) tamamlandığında `./gradlew testDebugUnitTest` çalıştırılarak mevcut tüm birim ve regresyon testlerinin %100 yeşil kaldığı doğrulanır; bir sonraki faza yalnızca testler tamamen yeşilken geçilir.
4. **Döngüsel Bağımlılık (Circular Dependency) Yasağı:**
   - Yeni koordinatörler birbirine doğrudan `EmochiRepository` referansı vererek döngü oluşturmaz.
   - Paylaşılan bağımlılıklar (DAO'lar, `ManagerIndex`, `callUtilityLlm` arayüzü/lambda'sı, `invalidateMemoryCaches` callback'i vb.) constructor üzerinden açık ve temiz biçimde enjekte edilir.
5. **Eşzamanlılık ve İptal Koruması:**
   - `CancellationException` hiçbir yeni delegasyon veya yardımcı katmanda yutulmaz; mevcut `Mutex` ve jenerasyon/iptal korumaları birebir korunur.

---

## 2. Sıralı 5 Fazlı Modüler Bölme Planı (En Düşük Riskten Başlayarak)

### Faz 1 — `BookDeterministicReplyEngine.kt` (`com.example.data.repository`)
- **Kapsam:** `generateDeterministicBookReply(...)` ve ona ait tüm deterministik kitap yanıt dalları ile `choiceIs(...)` yardımcıları.
- **Hedef:** Bağımsız bir `internal object BookDeterministicReplyEngine` (veya `internal class`) içine taşı; `EmochiRepository` içinden tek satırla delege et.
- **Neden İlk Faz?** Dış bağımlılığı en düşük ve tamamen izole bloktur; mimariyi sarsmadan hızlı ve güvenli ilk ayrımı sağlar.

### Faz 2 — `BotLifecycleAndRollbackManager.kt` (`com.example.data.managers`)
- **Kapsam:**
  - Bot CRUD işlemleri (`saveBot`, `deleteBot`, `cloneBot`, `resetMessagesForBot`, `resetBotMemoryAndEmotion`),
  - `TurnPreBaseline` yakalama, `finalizeTurnRollbackSnapshot`, atomik `rollbackMessageTurnData`, `rewindToMessage`,
  - Yıldızlı mesajlar ve Lorebook CRUD delegasyonları.
- **Hedef:** Bot yaşam döngüsü ve geri sarma/kurtarma mantığının tek sorumlusu hâline getir; `EmochiRepository` üzerinden mevcut public imzaları koruyarak delege et.

### Faz 3 — `MemoryVaultCoordinator.kt` (`com.example.data.managers`)
- **Kapsam:**
  - Neural Vault CRUD (`upsertNeuralVaultFact`, `aiUpdateNeuralVaultFact`, `aiDeleteNeuralVaultFact`),
  - Gizli Arka Plan RAG (`saveHiddenRagFragment`, `getHiddenRagFragmentCount`),
  - Yaşanan Anılar (`commitLivingMemory`), tur sonu hafıza küratörü (`extractAndCommitTurnMemories`),
  - Konsolidasyon, TTL/Soğuk Arşiv (`consolidateAndCleanBotMemories`, `reapExpiredMemories`, `reinforceRecalledFacts`),
  - Checkpoint / özet üretimi (`checkAndGenerateCheckpoint`) ve RAG test yardımcıları.
- **Hedef:** `MemoryRetrievalManager` önbellek temizliği (`invalidateMemoryCaches`) ve `callUtilityLlm` bağımlılığını temiz constructor parametreleriyle vererek bellek katmanını tamamen izole et.

### Faz 4 — `EmotionAndTimeCoordinator.kt` (`com.example.data.managers`)
- **Kapsam:**
  - `parseAndApplyEmotionUpdates`, `extractStateJson` ve `[[STATE_JSON]]` işleme,
  - Hikâye takvimi ve yaş ilerletme (`StoryTimeAdvanceResult`),
  - Başlangıç duygu analizi ve `baselineResultCache`,
  - Hassas tetikleyiciler (`evaluateSensitiveTriggers`, `evaluateSensitiveTriggersLive`), `pendingReappraisals` olgunlaşma/süre dolumu, `EmotionalRegulationOutput` ve kilometre taşları (`checkAndSaveMilestone`).
- **Hedef:** Tüm duygusal ve zamansal durum geçişlerini tek merkezde topla.

### Faz 5 — `ChatTurnCoordinator.kt` (`com.example.data.managers`)
- **Kapsam:**
  - Token bütçe hesabı (`getModelContextLimit`, `estimateTokenCount`, `trimMessagesToTokenBudget`),
  - Sohbet penceresi ve özetleme (`prepareContextAndSummarizeIfNeeded`, `summarizeAndArchiveOlderMessages`),
  - Tur hazırlama ve sonlandırma (`prepareNarrativeTurnContext`, `finalizeNarrativeTurnResponse`),
  - Yanıt üretimi (`generateAiReply`, `generateAiReplyStream`, `generateOpeningMessage`),
  - Yardımcı model çağrıları (`callUtilityLlm`) ve sağlayıcı bağlantı testleri.
- **Hedef:** Canlı sohbet turu orkestrasyonunu temiz, okunabilir ve kolay genişletilebilir hâle getir.

---

## 3. Paylaşılan Durum (Single Source of Truth) Düzeni

`EmochiRepository` içinde dağınık duran bellek içi durum haritalarını (`ConcurrentHashMap` vb.) doğrudan kendi sorumluluk sahibi koordinatöre taşı:
- `activeTurnBaselineMap` → `BotLifecycleAndRollbackManager`
- `lastLivingMemoryMsgCountMap`, `recentChannelAToolOpsMap` → `MemoryVaultCoordinator`
- `lastDetectedUserToneMap`, `lastTriggerMessageIndexMap`, `lastUnlockedMilestoneMap`, `activeInSceneCastMap`, `baselineResultCache` → `EmotionAndTimeCoordinator`
- `lastSummarizedMessageCount`, `regenerateCountMap` → `ChatTurnCoordinator`

Böylece her koordinatör kendi durumunun tek sahibi olur ve veri yarışı riski ortadan kalkar.

---

## 4. Final Doğrulama Kontrol Listesi

1. [ ] `EmochiRepository.kt` yalnızca temiz Facade delegasyonları ve geriye uyumlu `companion object` / tip tanımlarını barındırıyor.
2. [ ] 5 yeni koordinatör arasında hiçbir döngüsel bağımlılık bulunmuyor.
3. [ ] Proje içindeki hiçbir ana dosyada veya test dosyasında kırılan import, değişen imza veya davranış regresyonu yok.
4. [ ] `./gradlew testDebugUnitTest` ve `./gradlew assembleDebug` sıfır hata ile tamamen yeşil geçiyor.