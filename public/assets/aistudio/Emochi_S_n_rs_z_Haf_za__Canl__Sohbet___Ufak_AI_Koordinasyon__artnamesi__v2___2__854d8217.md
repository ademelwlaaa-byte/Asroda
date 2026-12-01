# 🏆 EMOCHI (ASRODA) — SINIRSIZ & OPTİMİZE HAFIZA, CANLI SOHBET & UFAK AI KOORDİNASYON ŞARTNAMESİ (v2)

> **⚠️ YAPAY ZEKA GELİŞTİRİCİSİ İÇİN KESİN MÜHENDİSLİK TALİMATI (ZERO-LAZINESS & PRODUCTION-GRADE):**
> Mevcut mimariyi, `[[STATE_JSON]]` sözleşmesini, `ExecutionMode.UTILITY` (Ufak AI) yapısını, `CancellationException` izolasyonunu, Mor Cam tasarım dilini ve mevcut tüm birim testlerini bozmadan; **kısmen sınırsız ve $O(1)$ token maliyetli 4 katmanlı hafıza mimarisini**, **Neural Vault vs. Gizli RAG dengesini**, **Anı (Living Memory) seçiciliğini**, **oto karakter soyadı/detay güncellemelerini**, **yardımcı model (`UtilityAiCoordinator`) eşzamanlılık korumasını** ve **diğer canlı sohbet sistemlerini** aşağıdaki 7 bölümde eksiksiz uygula.

---

## BÖLÜM 1 — Kısmen Sınırsız & Ultra-Optimize 4 Katmanlı Hafıza Mimarisi

### Temel Mühendislik İlkesi: "Sınırsız Depola, Sabit Tokenla ($O(1)$) Hatırla"
Binlerce mesajlık ve yüzlerce hikâye günlük bir sohbette hiçbir anlamlı bilgi **kalıcı olarak silinmemeli (`HARD DELETE` yasağı)**; ancak sohbet 50 mesaj da olsa 5.000 mesaj da olsa modele her turda gönderilen prompt bütçesi **sabit, hızlı ve temiz** kalmalıdır.

### 4 Katmanlı Bellek Piramidi
1. **L0 — Aktif Sohbet Penceresi (Working Memory):**
   - Modelin bağlam boyutuna göre dinamik aktif mesaj penceresi: `>= 128K` modellerde `maxWindow = 36`, `>= 64K` modellerde `28`, `<= 32K` modellerde `18`.
   - Özetleme tetiklendiğinde ani bağlam kopması yaşanmaması için `keepCount = 18` (dar modellerde `14`) mesaj aktif bırakılır.
   - `lastSummarizedMessageCount[bot.id]` yalnızca RAM'de değil, kalıcı depolamada (`SharedPreferences` veya son `MemoryCheckpointEntity` mesaj indeksi) tutulur; uygulama kapanıp açılsa bile özet sayacı sıfırlanmaz.
2. **L1 — Sıcak Bellek (Görünür Neural Vault `memory_facts` + `Yaşanan Anılar`):**
   - Kullanıcının Neural Vault ekranında görüp **düzenleyebildiği, silebildiği veya `★` kilitleyebildiği** yüksek değerli kalıcı gerçekler (`CORE`, `★`, `ARC` — `importance >= 6`).
   - Kapsam: kimlik (ad, soyad, lakap, yaş, meslek, memleket/ikamet), aile ve karakter ilişkileri, net tercihler/alışkanlıklar/fobiler/alerjiler, sırlar, verilen sözler, kalıcı yaralar, güçler/yetenekler, büyük görevler ve hikâye dönüm noktası olguları.
3. **L2 — Ilık Bellek (Gizli Arka Plan RAG `memory_fragments`):**
   - Kullanıcıyı Neural Vault ekranında gereksiz kalabalıkla boğmayan ama modelin sahne bütünlüğü için hatırlaması gereken ikincil detaylar (`EPHEMERAL`, `importance = 3..5`): o gün giyilen kıyafet, yenen yemek/içilen içecek, anlık mekân detayı, hava durumu, yan diyalog ipuçları, geçici eşyalar.
   - **Konu-Önekli Upsert:** `saveHiddenRagFragment` aynı `botId + subject + key` önekine sahip (veya `stemOverlapRatio >= 0.72f` + çelişkili) eski `RAG_EPHEMERAL` kaydını yenisiyle günceller (ör. `"Siyah yağmurluk"` → `"Kırmızı ceket"` olduğunda eskisiyle çakışmaz).
   - **Otomatik L2 → L1 Terfi:** Aynı gizli RAG detayı 3 farklı turda tekrar hatırlanırsa (veya küratör `importance >= 7` verirse) otomatik olarak görünür Neural Vault'a (`ARC`) terfi eder.
4. **L3 — Soğuk / Derin Arşiv (`isArchived = true` + Hiyerarşik Saga Özetleri + Geçmiş Mesaj Geri Çağırma):**
   - Yaşlanan `EPHEMERAL` ve `ARC` kayıtlar veritabanından **asla kalıcı silinmez**, yalnızca `isArchived = true` ile **Soğuk Arşiv**e alınır.
   - **Hiyerarşik 3 Seviyeli Özetleme Ağacı (Turn → Checkpoint → Saga/Dönem Özeti):**
     * Her ~20–25 mesajda bir `MemoryCheckpointEntity` oluşur.
     * Her **5 `MemoryCheckpointEntity`** biriktiğinde, en eski 5 checkpoint tek bir kompakt **Dönem / Saga Özeti (`epochSummary`)** olarak sıkıştırılıp kalıcı saklanır.
     * Promptta her zaman en fazla `1–2 Saga Özeti + son 2 Checkpoint` yer kaplar — böylece 5.000 mesaj sonra bile 1. bölümdeki ana olaylar asla kaybolmaz ve prompt boyutu sabit kalır!
   - **Akıllı Sıkıştırma (Zero-Loss Compaction):** Bir botun Soğuk Arşivindeki `EPHEMERAL` kayıt sayısı 500'ü aşarsa veritabanı şişmesini önlemek için yalnızca birebir kopya/aynı konulu eski kayıtlar tek satırda birleştirilir; benzersiz bilgiler asla silinmez.

### Yapılacaklar
1. **Giriş Kapısını Akıllılaştır (`MemoryEngine.kt` → `shouldExtractMemoriesForTurn`):**
   - Saf selamlaşma/dolgu mesajları (`"selam"`, `"tamam"`, `"aynen"`, `"devam et"`, `"hıhı"`) dışında, kullanıcı mesajı `>= 12` karakterse ve içinde kalıcı bilgi sinyali varsa küratörü mutlaka çalıştır.
   - Yüksek sinyal listesini genişlet: `"soyad"`, `"lakap"`, `"yaşıyorum"`, `"oturuyorum"`, `"memleket"`, `"doğum"`, `"okul"`, `"üniversite"`, `"takım"`, `"meslek"`, `"çalışıyorum"`, `"seviyorum"`, `"sevmiyorum"`, `"nefret"`, `"kahve"`, `"çay"`, `"yemek"`, `"evli"`, `"nişanlı"`, `"sevgili"`, `"kardeş"`, `"kuzen"`, `"amca"`, `"teyze"`, `"hala"`, `"dayı"`, `"arkadaş"`, `"düşman"`, `"patron"`, `"doktor"`, `"komiser"`, `"bina"`, `"evim"`, `"numara"`, `"sır"`, `"söz"`, `"yemin"`, `"yara"`, `"güç"`, `"yetenek"`, `"plan"`, `"görev"`, `"hedef"`, `"alerji"`, `"fobi"`, `"korku"`, `"hayal"`.
   - Kullanıcı mesajı `>= 22` karakter VE AI yanıtı `>= 120` karakterse (veya `isOocMeta == false` olup yeni özel isim/sayı/tarih içeriyorsa) küratörü çalıştır.

2. **Net Yönlendirme & Sıfır Kalıcı Silme (`MemoryEngine.kt` & `EmochiRepository.kt`):**
   - `shouldRouteToHiddenRag`: `isUserExplicit == true` VEYA `tier == CORE` VEYA `(tier == ARC && importance >= 6)` → **Görünür Neural Vault (L1)**; `tier == EPHEMERAL` (`importance = 3..5`) → **Gizli Arka Plan RAG (L2)**; `importance <= 2` → **DISCARD**.
   - `reapExpiredMemories`:
     * `EPHEMERAL` kayıtlar en az **5 hikâye günü VE en az 40 mesaj** dokunulmadığında `isArchived = true` (L3 Soğuk Arşiv) olur.
     * `ARC` kayıtlar en az **14 hikâye günü** dokunulmadığında `isArchived = true` olur.
     * `CORE` ve `★` kilitli kayıtlar asla arşivlenmez.

3. **Çok Sinyalli Geri Çağırma + MMR Çeşitlilik + Derin Hatırlama (`MemoryRetrievalManager.kt`):**
   - **Çok Sinyalli Skorlama Formülü:** Her aday bellek kaydı şu dengeli formülle puanlanır:
     $$\text{Score} = 0.40 \cdot S_{\text{BM25/TürkçeKök}} + 0.25 \cdot S_{\text{Semantik}} + 0.15 \cdot S_{\text{Varlık/Alias}} + 0.10 \cdot S_{\text{Önem}} + 0.10 \cdot S_{\text{Tazelik}}$$
   - **MMR (Maximal Marginal Relevance) Tekilleştirme:** Prompt bütçesini aynı bilginin 3 benzer kopyasına harcamamak için, seçilen adaylar arasında kelime/kök örtüşmesi `>= 0.75f` olan kopyaları ele; her token farklı ve yeni bir bilgi taşısın.
   - **Otomatik Soğuk Arşiv & Ham Mesaj Derin Hatırlaması (`deepRecallFromColdArchive` — `< 15 ms`):**
     * Kullanıcı geçmişe atıf yaptığında (`"hatırlıyor musun"`, `"ilk gün"`, `"eskiden"`, `"geçen hafta"`, `"verdiğim söz"`, `"önceki"`, `"nerede kalmıştık"`, `"kimdi"`) VEYA L1/L2 aktif aramasında güçlü eşleşme çıkmadığında (`topScore < 0.42f`):
       1. Önce **L3 Soğuk Arşiv (`isArchived = true`) + tüm `MemoryCheckpointEntity` + Saga Özetleri** üzerinde hızlı yerel Türkçe kök/BM25 araması yap.
       2. Hâlâ somut eşleşme yoksa ve sorguda özel isim/belirgin anahtar kelime varsa, aktif pencere dışındaki **eski Room `messages` satırları** üzerinde hafif bir `LIKE` / kök taraması (`searchHistoricalMessagesFallback`, maks 2 kısa kesit) yap.
       3. Bulunan en fazla **3 derin kayıt** `[DERİN HAFIZA HATIRLAMASI]` başlığıyla o turun promptuna enjekte edilir ve yeniden kullanıldığı için `lastConfirmedAt` güncellenerek tekrar L1/L2'ye **ısıtılır (re-warming)**!
   - **Kısa Mesajlarda Amneziyi Bitir (`HYBRID_FAST`):**
     * `"Devam et"`, `"Tamam"`, `"Peki"` gibi kısa mesajlarda bile en güncel/kilitli **6 CORE/★ Neural Vault gerçeği + son 2 Yaşanan Anı + son 2 Gizli RAG sahne detayı + son 1 Checkpoint** her zaman enjekte edilsin (`HYBRID_FAST` bütçesi `260 → 480` token).
     * Standart (`CO_PILOTED_AI`) bütçesi `750 → 950`, derin (`CO_PILOTED_DEEP`) bütçesi `1050 → 1300` token (<=32K modellerde `750` tavan); Gizli RAG fragment limiti `3 → 5`, `storyNotes`/`memoryNotes` satır limiti `25 → 40` olsun.

4. **Neural Vault Arayüzü (`NeuralVaultModal.kt`):**
   - Ana görünüm sade ve temiz kalsın (yalnızca önemli L1 `CORE`/`ARC`/`★` kayıtları — tek tıkla Düzenle / Sil / ★ Kilitle).
   - Alt/ikincil sekmede açılır-kapanır **"Arka Plan & Soğuk Arşiv (X kayıt)"** bölümü ekle: kullanıcı isterse arka plandaki veya soğuk arşivdeki bir detayı **"Vault'a Taşı (Önemli Yap)"** diyerek L1'e yükseltebilsin veya silebilsin.

---

## BÖLÜM 2 — Hafızanın Gerçekleri Değiştirmesini / Ezmesini Kalıcı Olarak Bitir

1. **Tekil (Single-Value) vs. Çoklu (Multi-Value) Konu Ayrımı (`MemoryEngine.kt` & `EmochiRepository.kt`):**
   - `resolveSemanticTopicBucket` sonucunu iki kesin sınıfa ayır:
     * **SINGLE_VALUE_BUCKETS (Tekil — yeni değer eskisini güvenle güncelleyebilir):** `age`, `residence`, `location`, `marital_status`, `outfit_appearance`, `current_mood_state`.
     * **MULTI_VALUE_BUCKETS (Çoklu/Birikimli — ASLA sadece konu eşleşti diye eskiyi ezme!):** `power_ability`, `mission_plan`, `relationship`, `health_injury`, `profession`, `trust_state`, `favorite_drink`, `favorite_food`, `secret`, `promise`, `allergy_phobia`.
   - `upsertNeuralVaultFact` içinde otomatik `supersededBy` yalnızca şu 3 durumda çalışsın:
     1. `exKey == normKey` VE konu `SINGLE_VALUE_BUCKETS` içindeyse, VEYA
     2. `isContradictingText(existing.value, cleanValue)` gerçek çelişki yakaladıysa (`sim >= 0.55f`), VEYA
     3. `sim >= 0.92f` olup yeni değer eskisinin daha zengin/güncel hâliyse (`cleanValue.length > existing.value.length`).
   - `existing.userCorrected == true` (`★`) kilitli kayıtlar `explicitUserOverride == true` olmadıkça hiçbir yolla değiştirilemez veya arşivlenemez.
2. **Küratöre Alaka + Tazelik Karma Önizlemesi Ver (`EmochiRepository.kt`):**
   - Sadece son 24 kaydı değil; son turdaki metinle en alakalı **14 mevcut kaydı + en son güncellenmiş 16 kaydı** tekilleştirerek (maks 30 kayıt, `[#ID]` etiketli) ver.
   - Küratör promptuna kesin sadakat kuralı ekle: *"Metinde açıkça geçmeyen hiçbir bilgiyi varsayma, abartma veya değiştirme."*

---

## BÖLÜM 3 — Ana Anı Sistemi (`Yaşanan Anılar / LivingMemoryPolicy`): Altın Oran Kalibrasyonu

1. **Dengeli Eşikler (`MemoryEngine.kt` → `LivingMemoryPolicy`):**
   - `MIN_SALIENCE = 7`, `LANDMARK_SALIENCE = 9`.
   - `MIN_MESSAGE_GAP_STANDARD = 4` (6'dan düşürüldü).
   - `MIN_MESSAGE_GAP_LANDMARK = 2` (4'ten düşürüldü).
   - `MIN_REALTIME_COOLDOWN_MS = 35_000L` (90 sn'den 35 sn'ye indirildi).
   - `MAX_NEW_MEMORIES_PER_STORY_DAY = 6` (4'ten 6'ya çıkarıldı; `isLandmark` kotayı aşabilir).
2. **Dengeli Küratör Promptu (`EmochiRepository.kt`):**
   - `"SOHBET TURLARININ %80-85'İNDE null OLMALIDIR"` gibi aşırı baskıcı ifadeyi kaldır.
   - **Kaydetme (`null`):** Sıradan selamlaşma, kısa soru-cevap, rutin geçiş turları.
   - **Mutlaka Kaydet (`salience 7..10`):** Önemli ilk tanışma/kimlik açığa çıkması, samimi itiraf veya sır paylaşımı, ciddi söz/yemin, büyük kavga/barışma/ihanet, belirgin romantik/duygusal yakınlaşma, kritik karar/kurtarma/kayıp.

---

## BÖLÜM 4 — Yardımcı Model (Ufak AI / `ExecutionMode.UTILITY`) Koordinatörü & Eşzamanlılık Koruması

### Sorun
Kullanıcı hızlıca arka arkaya mesaj attığında veya geri alma (`rewind`) yaptığında, bir önceki turun arka plan Ufak AI işi bitmeden yenisi başlarsa:
1. İki `UTILITY` işi aynı anda DB'ye yazıp **çift kayıt / race condition** oluşturur.
2. Eski turun geç biten yanıtı yeni turun üstüne yazarak **zaman sırasını bozar**.
3. Geri sarılmış/silinmiş turun eski Ufak AI işi sonradan bitip **hayalet veri** yazar.

### Yapılacaklar (`UtilityAiCoordinator.kt` — YENİ + `EmochiRepository.kt` Entegrasyonu)
1. **Bot Bazlı Seri Kuyruk & `Mutex` (`botWriteMutexes: ConcurrentHashMap<String, Mutex>`):**
   - Aynı `botId` için arka plan **yazma** yapan tüm Ufak AI işleri (Hafıza Küratörü + Kadro Güncelleme + Özetleme + Saga Sıkıştırma) **asla paralel çalışmaz**; bot bazlı `Mutex` ile kesinlikle sırayla yürütülür. Farklı botlar birbirini engellemez.
2. **Akıllı Birleştirme / Kuyruk Sıkıştırma (Turn Coalescing):**
   - Bir botun arka plan Ufak AI işi hâlihazırda çalışırken yeni bir tur biterse paralel ikinci bir çağrı başlatma; yeni turun `(userMsg, aiReply, messageIndex)` verisini `pendingTurnBuffer` kuyruğuna ekle.
   - Aktif iş bittiğinde kuyrukta bekleyen turlar varsa hepsini **tek bir birleşik batch** olarak tek `UTILITY` çağrısında işle (hem sırayı %100 korur hem API kotasından 2–3 kat tasarruf sağlar).
3. **Jenerasyon / Çağ Kilidi (`botGeneration: ConcurrentHashMap<String, AtomicLong>` — Hayalet Yazım Sıfır):**
   - `rewindToMessage`, `regenerate`, `clearChat` veya `deleteBot` çağrıldığı anda `invalidateBot(botId)` çağrılır: `botGeneration[botId]` `+1` artırılır, aktif arka plan `Job` anında iptal edilir (`cancel()`) ve `pendingTurnBuffer` temizlenir.
   - Her arka plan işi DB yazımına başlamadan hemen önce `Mutex` içinde `if (capturedGen != currentGen) return` kontrolü yapar; silinmiş turun verisi **asla** DB'ye sızmaz.
4. **Tek Çağrıda Birleşik Tur Sonu Analizi (Consolidated Post-Turn Utility):**
   - Tur sonunda ayrı ayrı 3 farklı Ufak AI çağrısı atmak yerine **tek bir yapısal JSON çağrısında** şunları birlikte üret: `facts` (L1 Vault + L2 Gizli RAG), `living_memory`, `cast_new`, `cast_updates`, `relations` (Bilgi Grafiği).
5. **Ön-Tur (Read-Only) vs. Arka-Tur (Write) Ayrımı & 60 sn Devre Kesici (Circuit Breaker):**
   - Tur öncesi okuma çağrıları (`UserSentimentAnalyzer` + `Co-Piloted RAG`) salt-okunurdur, `2.2–2.5 sn` yarış zaman aşımıyla paralel çalışır ve arka plan yazma kuyruğunu asla kilitlemez.
   - Ufak AI sağlayıcısı art arda `3` kez `429` / zaman aşımı / ağ hatası verirse `UtilityAiCoordinator` **60 saniyelik hafif devre kesici** açar; bu sürede %100 yerel motorlara düşer, 60 sn sonra tek denemeyle otomatik geri açılır. `CancellationException` asla hata sayılmaz.

---

## BÖLÜM 5 — Oto Karakter Algılama & Soyadı / Detay Güncelleme (`CastDetector` + `CastMemberManager` + `WorldStateManager`)

1. **Diyalog İçi Tanıtım & Soyad Kalıpları (`CastDetector.kt`):**
   - `STRIP_DQ_REGEX` uygulanmadan **önce** ham metinde Türkçe kendini tanıtma ve soyad yakalama kalıplarını çalıştır (`"Ben <Ad> <Soyad>"`, `"Adım <Ad> <Soyad>"`, `"İsmim <Ad> <Soyad>"`, `"<Ad>'(in|ın|un|ün|nin|nın) soyadı <Soyad>"`).
2. **Kullanıcı + AI Birleşik Tarama (`CastMemberManager.kt`):**
   - `detectAndRegisterCastMembers` içinde hem `userQuery` hem `aiReplyText` birlikte taransın.
   - Bilinen tek kelimeli bir karakterin yanında yeni büyük harfli kelime (`"Ali Yılmaz"`) veya `"soyadı"` geçerse Ufak AI tetiklensin.
3. **Ufak AI `"cast_updates"` Kanalı:**
   - Birleşik Küratör ve Micro-AI JSON şemasına `"cast_updates": [{"existing_name":"Ali","full_name":"Ali Yılmaz","aliases":["Komiser Ali"],"role":"Komiser","relation":"eski dost","age":34,"note":"..."}]` ekle.
4. **3 Tabloda Atomik Tam-Ad Yükseltme (`promoteCanonicalNameAcrossTables`):**
   - Mevcut kayıt otomatik veya manuel olsun, tek kelimeli isim (`"Ali"`) kesin tam-ad üst kümesine (`"Ali Yılmaz"`) yükseldiğinde:
     1. `cast_members` güncellenir ve eski `"Ali"` adı `aliases` listesinde saklanır; boş `role`/`age`/`description` alanları zenginleştirilir.
     2. `character_emotions` yeni tam ada taşınır (çift kayıt oluşmaz).
     3. `WorldStateManager.renameEntityInGraph(botId, oldName, newName)` ile `entity_relations` (Bilgi Grafiği) güncellenir ve yeni `relation` varsa grafa eklenir.

---

## BÖLÜM 6 — Diğer Canlı Sohbet Sistemleri (Hız, Tutarlılık, Dayanıklılık)

1. **Paralel Tur Hazırlığı (`EmochiRepository.kt` → `prepareNarrativeTurnContext`):**
   - `retrieveCoPilotedContext`, `UserSentimentAnalyzer.analyzeSentimentWithMicroAi`, `lorebookManager` ve yerel meta okumalarını `coroutineScope` içinde `async` ile paralel çalıştır (yanıt öncesi gecikme ~%50 düşer).
2. **Eksik `[[STATE_JSON]]` Kurtarma Ağı & Alias-Aware `cast_emo`:**
   - Model `[[STATE_JSON]]` yazmazsa yerel duygu analizinden hafif (`±1..±3`) güvenli güncelleme uygula.
   - `cast_emo` içinde `"Ali"` gelse bile `"Ali Yılmaz"` kaydını alias üzerinden bulup güncelle.
3. **Hikâye Takvimi Flashback Koruması (`TimePerception.kt`):**
   - `"Yıllar önce..."`, `"Geçen yıl..."`, `"Çocukken..."`, `"Eskiden..."` gibi geçmişe atıf yapan cümlelerin takvimi ileri sarmasını engelle.
4. **Bilgi Grafiği Alias Desteği (`WorldStateManager.kt`):**
   - `traverseRelationGraph` ve `detectAndResolveGraphQuery` başlangıç düğümünü `CastMemberEntity.aliases` üzerinden de eşleştirsin.
5. **Türkçe Ek Duyarlı Hassas Tetikleyiciler & OOC İzolasyonu:**
   - `"ihanet"` konusu `"ihanetin"`, `"ihanete"`, `"ihanetini"` biçimlerini de yakalasın; `isOocMeta == true` turlarında tetikleyici/ceza çalışmasın.

---

## BÖLÜM 7 — Zorunlu Doğrulama & Birim Test Paketi (`ChatSystemsUnlimitedMemoryAndUtilityTest.kt`)

Aşağıdaki **9 testi** ekleyip mevcut tüm testlerle birlikte `./gradlew testDebugUnitTest` %100 yeşil geçir:
1. **4 Katmanlı Sınırsız Hafıza & Soğuk Arşiv Re-Warming Testi:** Yaşlanan `EPHEMERAL`/`ARC` kayıtların kalıcı silinmeyip `isArchived = true` (L3) olduğunu; 200 mesaj sonra ilgili soru sorulduğunda `deepRecallFromColdArchive` ile geri çağrılıp prompta girdiğini ve `lastConfirmedAt` güncellenerek tekrar ısıtıldığını doğrula.
2. **Hiyerarşik Saga Özeti & Ham Mesaj Fallback Testi:** 5 `MemoryCheckpointEntity` biriktiğinde eski 5'linin tek `epochSummary` (Saga) olarak sıkıştırıldığını ve prompt token bütçesinin sabit kaldığını; L1/L2/L3'te olmayan çok eski bir ham mesaj detayının `searchHistoricalMessagesFallback` ile yakalandığını doğrula.
3. **Neural Vault (L1) vs. Gizli RAG (L2) Ayrımı, Upsert & MMR Tekilleştirme:** `"Soyadım Demir"` → L1 Vault; `"Siyah yağmurluk giydim"` → L2 Gizli RAG (sonra `"Kırmızı ceket"` gelince güncellenir, çiftlenmez); `%75+` örtüşen kopya adayların MMR ile elendiğini doğrula.
4. **Çoklu Alan Koruması (Sıfır Bozulma):** `güç: elektrik` + `güç: ışınlanma` ikisi de aktif kalır; `konum: İstanbul` → `Ankara` güncellenir; `★` kilitli kayıt asla ezilmez.
5. **Kısa Mesajda Hafıza & Anı Altın Oranı:** `"Devam et"` gönderildiğinde temel Vault + son Anılar + Gizli RAG gelir; `salience = 8` itiraf 4 mesaj / 40 sn sonra kaydedilir.
6. **`UtilityAiCoordinator` Seri Kuyruk & Coalescing Testi:** Aynı `botId` için art arda 3 arka plan işi tetiklendiğinde paralel çakışma olmadığını, 2. ve 3. turun tek bir birleşik batch'te sırayla işlendiğini doğrula.
7. **`UtilityAiCoordinator` Jenerasyon Kilidi (Rewind) & Circuit Breaker Testi:** Arka plan Ufak AI işi çalışırken `invalidateBot(botId)` çağrıldığında eski işin DB'ye **0 satır** yazdığını; art arda 3 hata sonrası 60 sn devre kesicinin açılıp yerel fallback'e düştüğünü ve `CancellationException`'ın hata sayılmadığını doğrula.
8. **Oto Karakter Soyadı Güncelleme & 3 Tablo Senkronizasyonu:** `"Ali"` → `"Ali Yılmaz"` yükseldiğinde `cast_members`, `character_emotions` ve `entity_relations` güncellenir, `"Ali"` alias olarak kalır ve `"Ali'nin kardeşi kim?"` doğru çözülür.
9. **Paralel Hazırlık, Flashback Koruması & Türkçe Ekli Tetikleyici:** `"Yıllar önce..."` takvimi ileri sarmaz; `"ihanetine dayanamıyorum"` tetikleyiciyi yakalar; `prepareNarrativeTurnContext` paralel çalışır.