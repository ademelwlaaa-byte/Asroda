# 🏆 ASRODA (EMOCHI) — 4'Ü 1 ARADA NİHAİ MASTER MÜHENDİSLİK, ÇEKİRDEK SİSTEMLER, RP STÜDYO, DALLANMA & PROAKTİF HATA AVI ŞARTNAMESİ

---

## BÖLÜM 0 — KESİN MÜHENDİSLİK ANAYASASI (İHLAL EDİLEMEZ EMİRLER)

Bu belge; uygulamanın **4 büyük mühendislik paketini** tek bir tutarlı omurgada birleştiren nihai geliştirici şartnamesidir:
1. **Çekirdek Motorlar:** `[[STATE_JSON]]` 4 katmanlı sıfır sızıntı kalkanı, yarım kalan mesajların (`MAX_TOKENS`/kopma) dikişsiz tamamlanması, 4 katmanlı sınırsız hafıza, Neural Vault & Anılar, AI destekli zaman algısı + 3 ay simülasyonu, yaşayan duygu motoru, üst düzey oto karakter ve `UtilityAiCoordinator` eşzamanlılık/rollback bütünlüğü.
2. **RP Stüdyo & Konfor:** `*Eylem*`/`"Diyalog"`/`(OOC)` biçimlendirme, makrolar, Türkçe sesli giriş (STT), merkezi Persona profilleri, TTS 2.0 (Duraklat/Devam + mini çubuk), çok kelimeli Türkçe Lorebook, API sağlık rozetleri ve Sihirbaz taslak koruması.
3. **Paralel Evrenler, Evrensel Aktarım & Büyük Sohbet Performansı:** Zaman-kesitli sohbet dallanması (`Chat Fork` + Dal Ağacı), Evrensel Linkten Bot İçe Aktarma (`Paylaş → Asroda`, Manuel & AI Tamamlama seçenekli), Hikâyeyi Temiz Roman/Kitap Formatında Dışa Aktarma (`.md`/`.txt`), Türkçe uyumlu akıllı sohbet içi arama ve 1.000+ mesajlık sohbetlerde sıfır kasma / atomik yedekleme güvenliği.
4. **Proaktif Derin Hata Avı:** Yalnızca listedekilerle yetinmeden tüm ekran, ViewModel ve veri katmanlarındaki gizli tasarım (`360dp`), konfor, mantık ve performans hatalarını bizzat bulup çözme.

### İhlal Edilemez Kurallar
1. **ASLA BASİTE KAÇMA (ZERO-SHORTCUT MANDATE):**
   - "Yaptım bitti", yüzeysel regex yaması, yarım bağlı buton, `TODO`, sabit sahte veri veya yalnızca mutlu senaryoda (happy path) çalışan kırılgan kod **KESİNLİKLE YASAKTIR**.
   - Her sistemi tasarlarken **başlangıcını, akış anını, uzun sohbetteki (500–1.000+ mesaj) davranışını, hata/timeout durumunu, iptalini, yeniden üretimini (`regenerate`), geri almasını (`rewind`) ve dallanmasını (`fork`)** uçtan uca düşünerek eksiksiz kodla.
   - Bir dosyaya dokunmadan önce o akışa bağlı tüm `Repository`, `Manager`, `Engine`, `DAO`, `Store`, `ViewModel`, `Modal` ve `Screen` katmanlarını baştan sona oku; bir yeri düzeltirken başka bir yeri bozma.
2. **SADECE PROMPTLA YETİNME — ARAŞTIRA ARAŞTIRA TÜM HATALARI BUL:**
   - Bu belgedeki maddeleri bitirdikten sonra **DURMA**. Projenin tüm UI, ViewModel ve veri katmanlarını aktif olarak tarayıp henüz yazılmamış tüm **kullanıcı konforu, gizli mantık ve dar ekran (`360dp`) tasarım hatalarını** bizzat bul ve profesyonelce düzelt (detaylar: **Bölüm 15**).
3. **TEST KOŞMA YASAĞI (ŞU AN İÇİN):**
   - **ŞU AN HİÇBİR BÖLÜM İÇİN UNIT/INSTRUMENTATION TEST YAZMA VE `./gradlew test*` KOŞMA.**
   - Tüm zamanını gerçek üretim kodu kalitesine, kenar durum (edge-case) onarımına, sessiz hataları bulmaya ve kullanıcı konforuna ayır.
   - Final doğrulaması için yalnızca `./gradlew :app:compileDebugKotlin` çalıştır ve **0 hata** ile derlendiğini doğrula.
4. **VERİ, EŞZAMANLILIK VE DİL GÜVENLİĞİ:**
   - `fallbackToDestructiveMigration` KESİNLİKLE yasaktır; mevcut Room verileri sıfır kayıpla korunur (şema değişikliği gerekirse güvenli `Migration` yaz).
   - `CancellationException` hiçbir `try/catch` bloğunda yutulmayacak ve kullanıcı iptali sağlayıcı sağlığını asla cezalandırmayacak.
   - Kullanıcıya görünen her metin, başlık, rozet, anı, duygu ve hata mesajı **%100 doğal, akıcı ve doğru Türkçe** olacak. `snake_case`, ham `#ID`, ham `:::`, ham `[[STATE_JSON]]`, robotik sistem şablonu veya teknik İngilizce istisna metni kullanıcıya **ASLA** görünmeyecek.

---

## BÖLÜM 1 — `[[STATE_JSON]]` %100 SIFIR SIZINTI KALKANI (4 KATMANLI MUTLAK ENGEL)

### Tespit Edilen Sızıntı Delikleri
- `StreamingTextSanitizer.kt` yalnızca çift köşeli `"[[state_json"` önekini tanıyor; tek köşeli `[STATE_JSON ...]`, boşluklu `[[ STATE_JSON ...]]`, kod bloğuna sarılı ```` ```json {"dom":...}``` ````, backtick'li/yıldızlı veya ham sondaki `{"dom":...}` varyantları ekrana sızıyor.
- `finish()` içindeki `lower.length < 3` kuralı akış `[[` veya `[S` üstünde kesildiğinde o artık karakterleri görünür metne basıyor.
- İç içe JSON dizisi (`[...]`) içeren tek köşeli etiketler ilk `]` karakterinde erken kapanıp kuyruğu sızdırıyor.
- `cleanEmotionTags` ve `ResponseSanitizer.kt` yeni kompakt P5 anahtarlarını (`"dom"`, `"aff"`, `"trs"`, `"cast_emo"`, `"skip"`, `"reapp"`) kaçırıyor.

### Kesin Çözüm
1. **Katman 1 — `StreamingTextSanitizer.kt` Yeniden Mimarisi:**
   - `[`, `<`, `` ` `` veya satır başında `{` / `S` (`STATE_JSON`) görüldüğünde akıllı lookahead tamponu aç (`[[state_json`, `[[ state_json`, `[state_json`, `[[memory_save`, `[character_emotion`, `[cast_member`, `[world_atmosphere`, `[active_memory_call`, `[emotion_update`, `state_json {`, protokol anahtarlı ```` ```json ````).
   - **Dengeli Parantez Takibi (`braceDepth` + `bracketDepth` + `inJsonString`):** JSON dizilerini ve kaçışlı stringleri doğru takip et; iç `]` yüzünden erken çıkma; etiket sonrası fazladan `]`, `}`, `` ` `` veya `**` artıklarını yut.
   - **`finish()` Koruması:** Akış bittiğinde `pending` içinde kalan `[`, `[[`, `[S`, `[[S`, `<t`, `` ``` `` gibi yarım protokol parçalarını (`length < 3` olsa bile) **ASLA** `visibleBuffer`'a salma.
2. **Katman 2 — Tek Otoriter `ProtocolTagStripper.stripAllInternalProtocols(raw: String): String`:**
   - Hem `EmochiRepository.cleanEmotionTags` hem `ResponseSanitizer.sanitizeForDisplay` bu tek kaynaktan beslensin.
   - Açık, kapalı, yarım kalmış, kod bloğu içinde veya ham sondaki tüm `STATE_JSON`, `<think>/<reasoning>/<thought>/<scratchpad>`, `[CHARACTER_EMOTION]`, `[CAST_MEMBER]`, `[ACTIVE_MEMORY_CALL]` ve kompakt state JSON (`"dom"` + `"aff"/"trs"/"cast_emo"/"skip"`) bloklarını anlatı metnine dokunmadan %100 temizle.
   - **Sıra Kuralı:** Temizlik yalnızca `parseAndApplyEmotionUpdates` ve araç çağrıları ham yanıtı işledikten **sonra** görünür metne uygulanır.
3. **Katman 3 (DB Yazım Kapısı) & Katman 4 (UI Son Filtresi):**
   - Room'a kaydedilen her `assistant` mesajı ve `MessageVersionEntity` yazılmadan önce `ProtocolTagStripper` süzgecinden geçsin.
   - `ChatMessageBubbles.kt` içinde hafif `remember` son filtresi uygula ki eski DB kayıtlarındaki sızıntılar bile ekranda görünmesin.

---

## BÖLÜM 2 — YARIM KALAN MESAJLARIN DİKİŞSİZ TAMAMLANMASI & AKILLI HATA KURTARMA

### Tespit Edilen Kök Nedenler
- OkHttp `callTimeout` aktif olarak akan uzun/düşünen yanıtları cümle ortasında kesiyor; kesilince `partialClean.length >= 25` kuralı 25 karakterlik yarım metni bile "başarılı" sayıyor.
- Gemini ve OpenAI-uyumlu streaming isteklerinde `maxOutputTokens` / `max_tokens` gönderilmediği için sağlayıcılar yanıtı 1024–2048 token'da kesiyor; `finishReason == "MAX_TOKENS" / "length"` denetlenmiyor.
- `SseStreamParser` son satır tamponu ve UI 33ms flush yarışı son kelimeleri düşürebiliyor.

### Kesin Çözüm (5 Katmanlı Tam Mesaj Garantisi)
1. **Akıllı Timeout Ayrımı (`ProviderFallbackManager.kt`):**
   - Streaming isteklerinde **hard `callTimeout` ile aktif akışı kesme!**
   - İki ayrı süre kullan: **İlk token bekleme (`firstTokenTimeoutMs`)**: `strict_api_timeout` açıkken `35 sn`, kapalıyken `120 sn`; **Parçalar arası sessizlik (`readTimeoutMs`)**: `28 sn` (aktif token geldikçe akış asla kesilmez).
2. **Bilinçli Çıkış Token Bütçesi (`resolveNarrativeMaxOutputTokens`):**
   - Gemini (`maxOutputTokens`), OpenAI-uyumlu (`max_tokens` / reasoning modellerde `max_completion_tokens`) ve Claude (`max_tokens`) için yeterli tavan gönder: standart/uzun hikâye `4096–6144`, reasoning/thinking modelleri (`r1`, `thinking`, `o1`, `o3`, `qwq`, `2.5-pro/flash`, `gemini-3/4`) için `8192`.
3. **Kesin Yarım-Kalma Dedektörü (`isMessageIncomplete`):**
   - `ModelResponseResult`, `StreamResult` ve `AiReplyResult` içine `finishReason: String` ve `isIncomplete: Boolean` ekle.
   - `finishReason` değeri `"MAX_TOKENS"`, `"length"`, `"max_tokens"`, `"incomplete"` ise VEYA beklenmeyen `IOException`/`EOFException`/`Timeout` olduysa VEYA temiz metin `>= 80` karakter olup cümle/diyalog bitirici (`.`, `!`, `?`, `…`, `"`, `»`, `”`, `*`, `)`) olmadan yarıda bittiyse `isIncomplete = true` işaretle.
4. **1 Seferlik Otomatik Dikişsiz Tamamlama + Tek Tıkla Manuel Tamamlama:**
   - **Erken kopma (`< 120` karakter):** Asla "başarılı" sayma; `onResetVisibleStream()` ile temizleyip yedek sağlayıcıya geç veya 1 kez temiz yeniden dene.
   - **Geç kesilme (`isIncomplete == true` ve `>= 120` karakter):**
     - Otomatik **1 seferlik sessiz devam tamamlaması** (`executeSeamlessContinuation`) çalıştır: yarım metnin son ~700 karakterini verip *"Önceki kelimeleri ASLA tekrar etme; kaldığın yerden aynı tonla dikişsiz devam edip sahneyi tamamla ve sona yalnızca [[STATE_JSON ...]] ekle"* talimatıyla gelen devamı akıllı sınır birleştirici (`joinSeamlessContinuation(prefix, suffix)`) ile mevcut balonun **doğrudan sonuna** ekle.
     - Otomatik tamamlama başarısız olursa mevcut temiz metni koru ve balonun altında **`✦ Yarım Kaldı · Devamını Tamamla`** (`completeTruncatedMessage(msgId)`) butonunu göster; basıldığında yeni balon açmadan aynı balonun sonuna dikişsiz eklesin.
5. **SSE Son Satır & UI Flush Garantisi (`SseStreamParser.kt` & `EmochiViewModel.kt`):**
   - `readLine() == null` olduğunda `dataBuffer` içindeki bekleyen son JSON parçasını mutlaka ayrıştırıp `emit` et; `pendingFlushJob` iptalinde final metin eksiksiz UI'a ve Room'a yazılsın.
6. **Akıllı Hata Kurtarma Şeridi (`ChatScreen.kt`, `ChatMessageBubbles.kt`):**
   - Hata türüne göre (`ProviderErrorCategoryClassifier`) net Türkçe teşhis + tek tıkla aksiyon butonları sun (`↻ Tekrar Dene`, `⚡ Yedek Sağlayıcıyla Dene`, `⚙️ API Ayarlarını Aç`, `🎭 Edebi Çerçeveyle Dene`).
   - Başarısız kullanıcı mesajlarında (`status == "failed"`) **`Gönderilemedi · Tekrar Gönder`** rozeti göster; kullanıcının yazdığı uzun RP metni asla kaybolmasın.

---

## BÖLÜM 3 — SOHBET ÜST ROZETLERİ (VARSAYILAN KAPALI + AYAR KONTROLÜ)

1. **`AppFeatureFlags.kt`:**
   - `KEY_TOKEN_COUNTER to false` ve `KEY_MEMORY_TIMELINE to false` yap (**varsayılan KAPALI**).
   - Mevcut kullanıcılar için tek seferlik güvenli geçiş bayrağı ekle (`prefs_chat_top_pills_default_off_v2`): kullanıcı bu anahtarlara özel dokunmadıysa başlangıçta `false` olsun.
2. **Ayarlar (`GlobalSettingsModal.kt` & `FeatureFlagsPanel.kt`):**
   - **Bağlam / Token Sayacını Göster** ve **Zaman Çizelgesi Kısayolunu Göster** anahtarlarını ekle; `StateFlow` üzerinden yeniden başlatmasız anında yansısın.
3. **Canlı Token Hesabı:**
   - Kullanıcı Token Sayacı'nı açtığında `bot.totalPromptTokens == 0L` ise `0 / 128.0K` yerine aktif mesajlar + sistem promptu + hafıza bloğundan anlık tahmini token'ı (`~1.8K / 128K`) göstersin.

---

## BÖLÜM 4 — ZAMAN ALGISI MOTORU & AI DESTEKLİ ZAMAN ATLAMASI SİMÜLASYONU (3 AY / 6 AY / 1 YIL)

1. **Tek Otoriter Hikâye Saati & 6'lı Gün Dilimi (`TimePerception.kt` & `SystemPromptBuilder.kt`):**
   - 6 sıralı dilim: `sabah (0)` → `öğle (1)` → `ikindi (2)` → `akşam (3)` → `gece (4)` → `gece_yarısı (5)`.
   - **Doğal Gün Devri:** `gece / gece_yarısı → sabah / öğle` geçişinde takvim otomatik **`+1` gün** devretsin.
   - **Net Sistem Prompt Çıpası:** Boş `[ZAMAN VE TAKVİM]:` satırını kaldır; her turda `Gün #{storyDayCounter} • Vakit: {prettySceneTime} {varsa • Tarih}` bloğunu net ver. Gerçek dünya telefon saati hikâye takvimini asla bozmasın.
2. **3 Katmanlı Hibrit Zaman Algılama (Çifte Toplama Korumalı):**
   - **Katman 1 — Açık Kullanıcı Zaman Komutu:** `PAREN_REGEX` parantezleri silmeden **önce** `parseExplicitUserTimeJump(userText)` ile `(3 ay geçsin)`, `[2 hafta sonra]`, `(ertesi sabah olsun)` komutlarını yakala.
   - **Katman 2 — Ana AI `skip` + Birleşik Ufak AI `"time_update"`:** Tur sonu birleşik `UtilityAiCoordinator` JSON şemasına `"time_update": {"changed", "days_delta", "new_scene_time", "is_flashback_or_future_plan", "confidence", "reason"}` ekle. Edebi geçişleri anla; **flashback/anı/rüya** ve **henüz gerçekleşmemiş gelecek planı/vaadi** (`"yarın buluşuruz"`, `"3 ay sonra görüşürüz"`) ifadelerini kesin reddet. `turnTimeAlreadyAdvanced` kilidiyle aynı turda çifte artış yapma.
   - **Katman 3 — Yerel Yedek & Sanity Clamp:** Çevrimdışı yedek + negatif değer engeli + metinde `hafta/ay/yıl/mevsim` yoksa tek turda `days_delta <= 7` tavanı + aynı dilimde 8+ tam tur geçildiyse Ufak AI'a nazik kontrol ipucu.
3. **AI Destekli Uzun Zaman Atlama Simülatörü (`StoryTimeSkipSimulator.kt` — `deltaDays >= 3`):**
   - **3 gün ve üzeri** atlamalarda (`1 hafta`, `1 ay`, `3 ay`, `1 yıl`) tek bir odaklı Ufak AI çağrısı (`maxTokens = 600`, `timeoutMs = 10_000L`) ile geçen süreyi simüle et:
     - Girdiler: atlanan süre, senaryo, `storyNotes`, en önemli 10 Neural Vault gerçeği, açık kırgınlıklar, ana bot + en fazla **6 aktif yan karakterin** duyguları, son 3 mesajın duygusal atmosferi.
     - Çıktı JSON: `elapsed_summary`, `world_changes`, `main_emotion_shift`, `cast_shifts` (%100 doğal Türkçe).
   - **Sert Abartı Koruması (Kotlin Clamp):**
     - `3–13 gün`: sevgi/güven `±6`, öfke/üzüntü/kırgınlık `±12`.
     - `14–60 gün`: sevgi/güven `±12`, öfke/üzüntü/kırgınlık `±20`.
     - `61+ gün`: sevgi/güven `±18`, öfke/üzüntü/kırgınlık `±28`.
     - Atlama öncesi ağır ihanet veya `trust < 25` varsa ve ayrı kaldılarsa AI bir anda `+18 sevgi` veremez.
   - **Atomik Yan Etkiler & Rollback:** Ana bot + tüm ilgili yan karakterler + yaşlar + `pending_reappraisals` güncellenir; özet bir sonraki turun sistem promptuna `[GEÇEN SÜRE SİMÜLASYONU]` olarak enjekte edilir, Gizli RAG + `storyNotes`'a işlenir ve tamamı `TurnRollbackSnapshotEntity` ile %100 geri alınabilir olur.

---

## BÖLÜM 5 — ÜST DÜZEY OTO KARAKTER MOTORU & YAŞAYAN DUYGU SİSTEMİ

### 1. Oto Karakter Motoru (`CastDetector.kt`, `CastMemberManager.kt`, `WorldStateManager.kt`)
- **Canlı Sohbete Kesin Bağlantı:** Şu an çağrılmayan `detectAndRegisterCastMembers` canlı tur sonu akışına (`UtilityAiCoordinator` içinde) bağlanır; hem `userText` hem `aiReply` birlikte taranır. `STRIP_DQ_REGEX` öncesinde Türkçe kendini tanıtma ve soyad/unvan kalıpları yakalanır.
- **Anlatısal Önem Puanlama (`CastSignificanceScorer`, eşik `>= 65`) + Aday Havuzu (`pendingCastMentions`):**
  - Diyalog (+35), kullanıcı hitabı/tanıtımı (+30), akrabalık/rol (+25), yüksek etkili eylem (+20), 2+ tur tekrar (+30).
  - **Sert Eleyiciler:** İsimsiz figüranlar (`garson`, `taksici`, `koruma`, `maskeli saldırgan`, `konsey üyesi`, `öğrenci`, `adam`, `kadın`, `ses`, `gölge`) ve mekân/okul/güç adları (`Nevermore`, `Ana Malikane`, `Üçüncü Form`, `Kırmızı Gözler`) **ASLA** kadroya giremez.
  - İlk geçişte `35..64` puan alan belirsiz isimler `pendingCastMentions` havuzunda bekler; 2. etkileşimde anında kadroya terfi eder.
- **Birleşik Ufak AI (`cast_new` + `cast_updates`) & 4 Tablolu Atomik Soyadı Yükseltme:**
  - `"Marie"` → `"Marie Vance"` veya `"Ali"` → `"Ali Yılmaz"` ortaya çıktığında (otomatik veya manuel fark etmeksizin) eski ad `aliases` içine alınır; **`cast_members`**, **`character_emotions`**, **`entity_relations` (Bilgi Grafiği)** ve **`memory_facts`** atomik senkronize edilir.

### 2. Yaşayan Duygu Motoru & İlişki Zaman Çizgisi (`EmotionEngine.kt`, `EmochiRepository.kt`, `ChatOverlays.kt`)
- **Gerçekçi Başlangıç Duyguları:** Yeni/şablon yan karakterler `%5/%10` donmasıyla değil; müttefik/tanıdık `35..50`, soğuk/şüpheci `25..35`, açık düşman `5..15` ile başlar.
- **Evren Modu Sahne Karakteri Odağı:** Kullanıcı doğrudan bir karakterle etkileşime girdiğinde (`"Marie'ye sarıldım"`) hem `cast_emo` (alias-aware) hem eksik `[[STATE_JSON]]` kurtarma ağı (`emotion_fallback` / yerel ton) o karakterin duygusunu aktif günceller. OOC turlarında hiçbir duygu/tetikleyici değişmez.
- **Sahte Gün 1 Eşiklerini Bitir (`checkAndSaveMilestone`):** Botun başlangıç taban puanı (`baselineVal`) eşiğin üstünde/eşitse (`baselineVal >= def.threshold`) o eşiği DB'ye hiç yazma; yalnızca gerçekten aşağıdan yukarıya geçildiğinde (`prevVal < threshold && value >= threshold && messageCount >= 6`) kaydet.
- **Kompakt Zaman Çizelgesi (`Duygu` Sekmesi):** Ekranda 2 sayfa uzamak yerine yalnızca **son 3 önemli anı** (öncelikle `✦ Hikaye Anları`) kompakt göster + **`"Tüm Zaman Çizgisini Gör (N) ›"`** butonuyla filtreli (`Tümü / Hikaye Anları / İlişki Eşikleri`) tam modal aç.

---

## BÖLÜM 6 — 4 KATMANLI SINIRSIZ HAFIZA, NEURAL VAULT & ANILAR KÖKTEN ONARIMI

1. **4 Katmanlı Piramit (L0 → L1 → L2 → L3):**
   - **L0 Aktif Pencere:** `>=128K` modellerde `36`, `64K`'da `28`, `<=32K`'da `18` mesaj; özetleme işareti kalıcı; özetleme sonrası en az `18` mesaj korunur.
   - **L1 Sıcak Neural Vault (`memory_facts`):** Önemli kalıcı gerçekler (`kimlik`, `ilişki`, `sır`, `söz`, `güç/eşya`, `yara`, `tercih/alerji`). Yalnızca `SINGLE_VALUE_BUCKETS` (`age`, `location`, `residence`, `marital_status`, `outfit_appearance`) otomatik üstüne yazılabilir; `MULTI_VALUE_BUCKETS` (`power_ability`, `mission_plan`, `relationship`, `health_injury`, `secret`, `promise`) yalnızca açık çelişkide güncellenir, eski doğru gerçek asla ezilmez. `★` kilitli kayıtlar dokunulmazdır.
   - **L2 Ilık Gizli RAG (`memory_fragments`):** Sahne detayları (`kıyafet`, `yemek`, `anlık konum/hava`, `küçük ipuçları`) konu-önekli upsert ile tutulur; 3 farklı turda tekrarlanan detay otomatik Vault'a terfi eder.
   - **L3 Soğuk Arşiv + Hiyerarşik Saga Özetleri:** Sıfır kalıcı silme (`isArchived = true`); eski konu açıldığında `< 15 ms` yerel aramayla Soğuk Arşiv'den ve eski Room mesajlarından geri çağrılıp tekrar ısıtılır. Her 5 checkpoint tek **Dönem/Saga Özeti**ne sıkıştırılarak $O(1)$ sabit token bütçesi korunur.
   - **Kısa Mesajlarda Amneziyi Bitir (`HYBRID_FAST`) & MMR Tekilleştirme:** `"Devam et"`, `"Tamam"`, `"Sarıldım"` gibi mesajlarda bile çekirdek `6 ★/CORE` + son `2` Anı + son `2` Gizli RAG + son `1` Checkpoint her zaman gönderilsin; MMR ile kopya cümleler elensin.
2. **Anılar (Living Memory) Sistemi & Tasarım Onarımı (`BotSettingsModal.kt`, `EmochiRepository.kt`):**
   - Robotik `"Duygusal Olgunlaşma: ... hassas yarası tetiklendi"` şablonunu Anılar'a basmayı **kaldır**.
   - Evren modunda POV karakteri asla evren başlığı olamaz; gerçek karakter adı + doğru Türkçe iyelik eki (`Marie'nin Gözünden`, `Aiden Blackwood'un Gözünden`) kullan.
   - Dengeli eşikler (`MIN_SALIENCE = 7`, `MIN_MESSAGE_GAP_STANDARD = 4`, `MIN_MESSAGE_GAP_LANDMARK = 2`, `MIN_REALTIME_COOLDOWN_MS = 30_000L`, `MAX_NEW_MEMORIES_PER_STORY_DAY = 6`, ilk 4 mesajda `lastCount <= 0` muafiyeti).
   - **Dev Boş Mor Kutu Düzeltmesi (`BotSettingsModal.kt` ~L1777):** Sol `Text`'e `Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis`, sağ rozete `maxLines = 1, softWrap = false` ver. Uzun anılar `maxLines = 4` ile başlasın, dokununca `animateContentSize` ile açılsın; Düzenle/Sil ekle; banner sayısını `visibleVaultFacts.size` ile eşitle.
3. **Neural Vault Arayüz & Veri Kalitesi (`NeuralVaultModal.kt`):**
   - **Sabit Kart (`NEV/ERM/ORE` Ezilmesi + `:::`):** Başlığı tam genişlik üst satıra (`fillMaxWidth()`, `maxLines = 2`), kategori rozetini alt satıra koy; `:::` ayırıcılarını `\n• ` madde işaretine çevir; sabit kayıtlara Düzenle ekle.
   - **Otomatik Kartlar:** Teknik `#247` DB ID'sini ekrandan gizle, tüm `snake_case` anahtarları `humanizeTurkishTitle` ile temizle (`hyde_kimligi` → `Hyde Kimliği`), `"hikâye"` yerine gerçek karakter öznesi kullan, tekrarlayan `AI OTOMATİK` rozetini kaldır, `48.dp` dev butonları zarif **`34.dp`** butonlara çek ve `Gizli RAG` sekmesinden tek tıkla **"Vault'a Taşı"** / **"Sil"** sun.

---

## BÖLÜM 7 — PROMPT MİMARİSİ, EŞZAMANLILIK (`UtilityAiCoordinator`) VE SÜRÜM/ROLLBACK BÜTÜNLÜĞÜ

1. **Çelişkisiz 5 Katmanlı Sistem Promptu (`SystemPromptBuilder.kt`) & Paralel Hazırlık:**
   - P1 (Kimlik/Evren/God-modding yasağı) → P2 (Canlı Zaman/Simülasyon/Duygu) → P3 (Sahnedeki Aktif Kadro + Bilgi Grafiği) → P4 (4 Katmanlı Hafıza + Lorebook) → P5 (Kompakt `[[STATE_JSON]]`; saf OOC'de kapalı).
   - `RepetitionDetector.kt` tekrarlanan açılış kalıplarını ve klişe jestleri yakalasın.
   - `prepareNarrativeTurnContext` içinde bağımsız **RAG**, **Duygu Analizi**, **Lorebook** ve **Meta/Rutin** sorgularını `coroutineScope` içinde **paralel (`async`)** çalıştır (TTFT ~%50 düşer).
2. **`UtilityAiCoordinator.kt`:**
   - Bot bazlı `Mutex` + `generationToken: AtomicLong` + `pendingTurnBuffer` (turn coalescing).
   - `rewind`, `editMessage`, `regenerate`, `switchMessageVersion`, `resetChat` anında `invalidateBot(botId)` ile eski arka plan işini iptal et (hayalet yazım sıfır).
   - Art arda 3 başarısız/timeout çağrıda 60 sn devre kesici açıp yerel motora geç.
3. **Yeniden Oluşturma & Sürüm Geçişi (`‹ 1 / 2 ›`):**
   - İlk yanıt (`versionIndex = 0`) daima korunur; akış hata/iptal olursa önceki sağlam sürüm geri gelir; sürüm değişiminde metinle birlikte duygu, takvim ve yan karakter durumu da atomik senkronize olur; `_isSending == true` iken butonlar kilitlidir.

---

## BÖLÜM 8 — RP STÜDYO YAZMA/OKUMA KONFORU & MERKEZİ PERSONA PROFİLLERİ

1. **Ölü Yardımcı Sınıfları Canlandır (`ChatInputDock.kt`):**
   - **`ChatInputQuickSyntaxHelper`:** `TextFieldValue` seçim/imleç destekli **`*Eylem*`**, **`"Diyalog"`**, **`(OOC)`** hızlı biçimlendirme tuşları (seçili metni sarar, boşsa imleci ortaya koyar).
   - **`RoleplayMacroStore`:** Sık kullanılan RP komutlarını tek dokunuşla ekleyen + özel makro ekleme/düzenleme/silme destekli Mor Cam `RoleplayMacrosSheet`.
   - **`QuickReplyChipsHelper`:** İsteğe bağlı (`+` menüsünden "✨ Hamle Öner" veya ayardan açılan) 3 bağlam uyumlu Türkçe RP başlangıç önerisi.
   - **Ücretsiz Türkçe Sesli Giriş (`ChatVoiceInputController.kt`):** Android `SpeechRecognizer` (`tr-TR`, `RECORD_AUDIO` izin kontrolü, kısmi sonuç canlı yazım; desteklemeyen cihazda güvenli gizleme).
2. **Edebi Okuma & Mesaj Hızlı Kısayolları (`ChatMessageBubbles.kt`):**
   - `*eylem*` (lavanta-gümüş italik), `"diyalog"` (yüksek kontrast krem-beyaz), `**vurgu**` ayrımı; Türkçe tek tırnak kesmeleri (`Aiden'ın`, `Marie'ye`) asla diyalog sanılmasın.
   - Mesaj aksiyon menüsüne **`📌 Hafızaya Sabitle (Neural Vault)`** ve **`📖 Lorebook'a Ekle`** kısayolları ekle.
3. **Merkezi Kullanıcı Kimlik Profilleri (`UserPersonaStore.kt`):**
   - `UserPersona(id, name, tagline, description, isDefault, updatedAt)` — `SharedPreferences` JSON + `StateFlow` (maks 20 persona) + `BackupSnapshotManager` yedekleme desteği.
   - 3 noktada entegre et: `GlobalSettingsModal` (`UserPersonaManagerModal`), `CreateBotWizardScreen` Adım 2 (`✦ Kayıtlı Kimlikten Seç` + "Personalara Kaydet") ve `BotSettingsModal` Kimlik sekmesi (aktif sohbette tek tıkla kimlik değiştirme).

---

## BÖLÜM 9 — PROFESYONEL SESLİ OKUMA (TTS 2.0)

1. **`ChatTtsManager.kt`:**
   - `TtsPlaybackState(messageId, isPlaying, isPaused, isLoading, currentSentenceIndex, totalSentences, speechRate, engineLabel)` StateFlow'u ekle.
   - Hem Edge Neural TTS (`MediaPlayer`) hem cihaz `TextToSpeech` için kusursuz **`pause()` / `resume()`**, kalıcı hız ayarı (`0.85x`, `1.0x`, `1.15x`, `1.3x`) ve cümle `N` çalarken `N+1` için **ön-yükleme (prefetch)** ekle.
2. **Mini Sabit Mor Cam Ses Çubuğu (`ChatScreen.kt`):**
   - Aktif okuma varken `ChatTopBar` altında ince, tek satırlık animasyonlu ses çubuğu (ilerleme çizgisi, Duraklat/Devam Et, hız hapı, okunan mesaja git, Kapat `✕`).
3. **Yaşam Döngüsü Güvenliği:** Bot değişiminde, sohbetten çıkınca, mesaj silinince veya `AUDIOFOCUS_LOSS` durumunda ses temizce dursun, `MediaPlayer` sızıntısı olmasın.

---

## BÖLÜM 10 — LOREBOOK TÜRKÇE MOTORU, API SAĞLIĞI, SİHİRBAZ TASLAK KORUMASI & PROAKTİF BİLDİRİMLER

1. **Çok Kelimeli Türkçe Ek & Yumuşama Eşleştiricisi (`LorebookManager.kt` & `LorebookManagerModal.kt`):**
   - Çok kelimeli anahtar kelimelerde (`"kara kule"`, `"kırmızı göz"`, `"kadim kılıç"`, `"ana malikane"`) son ve ara kelimelerde Türkçe çekim eki + ünsüz yumuşaması (`p/b, ç/c, t/d, k/ğ` + `stemToken`) desteği ekle (`"kara kuleye"`, `"kırmızı gözleri"`, `"kadim kılıcını"` kesin eşleşsin; `stem.length < 3` yanlış pozitif koruması olsun).
   - `LorebookManagerModal` içine örnek cümleyle hangi maddelerin tetikleneceğini anlık gösteren **Anahtar Kelime Test Kutusu** ekle.
2. **API Merkezi & Sağlayıcı Sağlığı (`ApiHubSheets.kt` & `GlobalSettingsModal.kt`):**
   - Her sağlayıcı kartında `ProviderHealthTracker` verisiyle canlı sağlık rozeti (`● Aktif · 1.2 sn`, `● Yavaş`, `● Beklemede · 42 sn` + **"Beklemeyi Sıfırla"**), özel API'de canlı URL önizlemesi ve okunaklı renk kodlu Fallback Günlüğü.
3. **Bot Sihirbazı Taslak Koruması (`WizardDraftStore.kt` & `CreateBotWizardScreen.kt`):**
   - 6 adımlı sihirbazda 500ms debounce otomatik taslak kaydı, geri tuşunda onay penceresi (`Taslağı Saklayıp Çık` / `Taslağı Sil` / `Devam Et`), tekrar girişte kurtarma şeridi ve adım değişiminde `ScrollState`'in en üste (`0`) alınması.
4. **Proaktif Bildirim Spam Kilidi (`ProactiveMessageWorker.kt` & `MainActivity.kt`):**
   - Kullanıcı son proaktif mesaja yanıt vermediyse üst üste 2. proaktif mesaj üretme; bildirime tıklayınca doğrudan ilgili bot açılsın ve geri tuşu güvenle Botlarım listesine dönsün.

---

## BÖLÜM 11 — AAA SOHBET DALLANMA SİSTEMİ (PARALEL EVRENLER & DAL AĞACI)

1. **Atomik & Zaman-Kesitli Dallanma (`EmochiRepository.forkConversationAtMessage`):**
   - Herhangi bir mesajdan (`sourceBotId`, `targetMessageId`, opsiyonel `customBranchLabel`) tek bir `db.withTransaction` içinde paralel zaman çizelgesi aç; **orijinal sohbete hiçbir şekilde dokunma**.
   - `0..targetIdx` mesajlarını yeni ID'lerle kopyala; `memory_facts`, `memory_events`, `memory_fragments`, `memory_checkpoints`, `entity_relations`, `cast_members`, `character_emotions`, `milestones`, `routines`, `sensitive_triggers` ve `bot_lorebook_links` kayıtlarının **yalnızca `<= targetTimestamp` / `<= targetMsgCount`** kesitini kopyala; varsa tam o mesaj anındaki `TurnRollbackSnapshotEntity` duygu/takvim durumunu yeni dala uygula.
2. **Dallanma UI & Görsel Dal Ağacı (`ChatBranchTreeModal.kt`, `ChatOverlays.kt`, `ChatTopBar.kt`, `BotListScreen.kt`):**
   - Mesaj aksiyon menüsüne `"🌿 Buradan Dallan (Paralel Evren)"` ekle (opsiyonel dal adı + *"Orijinal sohbetin hiç değişmez"* açıklaması).
   - Aktif botun dal ailesinde `> 1` dal varsa `ChatTopBar`'da kompakt `🌿 Dallar (N)` hapı görünsün; dokunulunca tüm dalları hiyerarşik ağaç görünümüyle listeleyen, tek dokunuşla geçiş, yeniden adlandırma ve güvenli silme sunan `ChatBranchTreeModal` açılsın.

---

## BÖLÜM 12 — EVRENSEL LİNKTEN BOT İÇE AKTARMA (`BotLinkImporter` + `PAYLAŞ → ASRODA`)

1. **Güvenli Link Çıkarıcı (`app/src/main/java/com/example/util/BotLinkImporter.kt`):**
   - Harici HTML kütüphanesi eklemeden `OkHttp` + Kotlin Regex + `org.json` kullan; yalnızca `https://` kabul et, yerel/özel ağ IP'lerini (`127.0.0.1`, `192.168.x`, `10.x`, `localhost`, `file://`) SSRF güvenliği için reddet.
   - Paylaşım metninden ilk `https://` URL'sini ayıkla (`extractFirstHttpsUrl`); `og:title`, `og:description`, `og:image`, `<script type="application/ld+json">` / `__NEXT_DATA__` meta verilerini çek, kapağı mevcut `AvatarOptimizer` ile Micro-WebP avatara çevir. Korumalı/Cloudflare sayfada çökme, `blockedOrProtected = true` dön.
2. **İki Seçenekli Kullanıcı Akışı (`ImportBotFromLinkDialog` — `CreateBotWizardScreen`):**
   - Linkten alınanları önce net durum rozetleriyle göster (`✓ İsim`, `✓ Avatar`, `✓ Açıklama`, `○ Kişilik eksik`).
   - Kullanıcıya iki net seçenek sun:
     - **`✏️ Kalanını Kendim Ayarlayayım`** (`buildManualDraft` — 0 token, sadece alınanları sihirbaza doldurur)
     - **`✨ Eksikleri AI Tamamlasın`** (`buildAiEnrichedDraft` — Ufak AI ile eksik kişilik, senaryo ve Türkçe açılış sahnesini tamamlayıp sihirbaza doldurur; çevrimdışıysa manuel taslağa düşer).
3. **Android `Paylaş → Asroda` (`AndroidManifest.xml` & `MainActivity.kt`):**
   - `ACTION_SEND` (`text/plain`) ile başka uygulamadan paylaşılan linki yakalayıp `CreateBotWizardScreen` + `ImportBotFromLinkDialog`'u o linkle hazır aç.

---

## BÖLÜM 13 — HİKÂYEYİ ROMAN FORMATINDA DIŞA AKTARMA, AKILLI ARAMA & BÜYÜK SOHBET PERFORMANSI

1. **Hikâyeyi Temiz Roman / Kitap Formatında Dışa Aktarma (`StoryNovelExporter.kt`):**
   - `BotSettingsModal` (Yedek & Klon bölümü) içine **`📖 Hikâyeyi Roman Olarak Dışa Aktar (.md / .txt)`** ekle:
     - Tüm `[[STATE_JSON]]`, protokol etiketleri ve isteğe bağlı olarak OOC parantez mesajlarını temizler; hikâye günlerine (`Bölüm / Gün #1`, `Gün #2`...) göre başlıklandırıp tertemiz okunabilir roman dosyası olarak Android Paylaş / Kaydet (`SAF`) ile dışa aktarır.
2. **Türkçe Duyarlı Akıllı Sohbet İçi Arama (`ChatScreen.kt` & `ChatTopBar.kt`):**
   - Sohbet içi aramada Türkçe büyük/küçük harf duyarsız (`İ/i`, `I/ı`, `Ş/ş`, `Ğ/ğ`, `Ü/ü`, `Ö/ö`, `Ç/ç`) eşleşme, toplam sonuç sayacı (`3 / 14`), `↑` / `↓` ile sonuçlar arası zıplamasız geçiş ve eşleşen kelimenin balon içinde yumuşak altın/lavanta vurgulanması.
3. **1.000+ Mesajlık Sohbetler İçin Performans & Atomik Yedekleme Güvenliği:**
   - Çok uzun sohbetlerde `ChatScreen` açılışında tüm mesajları tek seferde ağır regex/annotated-string ile main thread'de parse etmeyi önle; görünür pencere ve `remember(msg.id, msg.text)` ile akıcı 60fps kaydırma sağla.
   - `BackupSnapshotManager.kt` yedekleme/geri yükleme akışının tüm yeni tabloları (`message_versions`, dallanma alanları, `UserPersonaStore`) kapsadığını, şema sürümünü doğruladığını ve bozuk yedek dosyasında mevcut veritabanını bozmadan güvenli hata verdiğini garanti et.

---

## BÖLÜM 14 — SOHBET KONFORU, SCROLL / KLAVYE MANTIĞI & GÖRSEL HATA TEMİZLİĞİ

1. **Okuma-Öncelikli Akıllı Scroll (`ChatScreen.kt` & `ChatScrollPolicy.kt`):**
   - Yeni AI yanıtı akmaya başladığında ve tamamlandığında balonun **ilk satırı** ekrandaysa ekranı **ASLA zorla en alta sürükleme** — mesajın başlangıcını viewport üstünde sabit tut ki kullanıcı başından rahatça okusun. Kullanıcı en altta değilse sağ altta kompakt Mor Cam `↓` butonu görünsün.
2. **Mesaj Düzenleme Ekran Konumu (`ChatScreen.kt` & `ChatOverlays.kt`):**
   - `editingMessageId != null` iken klavye (`isImeVisible`) açılma efektinin listeyi `totalItems - 1`'e fırlatmasını **KESİN ENGELLE**; doğrudan düzenlenen mesajı klavyenin hemen üstünde sabitle (veya `imePadding()` destekli odaklı Mor Cam düzenleme penceresiyle arka plan listesini 1 piksel bile kaydırmadan düzenlet).
3. **Kesilen Yazıların Temizlenmesi (`BotSettingsModal.kt`):**
   - Alt 3 hızlı aksiyon kartındaki `Sistem Pr...`, `Yedek & K...`, `Sahneyi yen...` kırpılmalarını (`Prompt` / `Canlı yönerge`, `Yedekle` / `Klon & aktar`, `Sıfırla` / `Sahneyi temizle`) ve Duygu Stüdyosu butonundaki `Gelişmiş Duygu & Yan Karakter Stüdyosunu Aç (...` kırpılmasını (`✦ Duygu & Kadro Stüdyosu (N Karakter) ›`, `maxLines = 1`) tamamen düzelt.

---

## BÖLÜM 15 — PROAKTİF DERİN ARAŞTIRMA & UYGULAMA GENELİ HATA AVI (ZORUNLU)

Yukarıdaki 14 bölümü bitirdikten sonra **DURMA**. Uygulamanın tüm ekranlarını ve veri katmanlarını (`ChatScreen`, `ChatTopBar`, `ChatInputDock`, `ChatMessageBubbles`, `ChatOverlays`, `BotListScreen`, `BotCardItem`, `CreateBotWizardScreen`, `BotSettingsModal`, `GlobalSettingsModal`, `NeuralVaultModal`, `CharacterEmotionControlModal`, `ApiHubSheets`, `LorebookManagerModal`, `ExploreTabContent`, `BooksTabContent`, `MainActivity`, `EmochiViewModel`, `EmochiRepository`) tara ve **bu promptta yazmayan** şu 4 kategorideki tüm hataları bizzat bulup düzelt:

1. **Dar Ekran (`360dp`) & Layout Hataları:** `Row` içinde `weight(1f)` eksikliğiyle ezilen metin/rozetler, `...` ile kesilen temel butonlar, `statusBarsPadding` / `navigationBarsPadding` / `imePadding` çakışmaları, `32.dp` altındaki tıklaması zor ikonlar ve düşük kontrastlı yazılar.
2. **Kullanıcı Konforu (UX) Hataları:** Çift tıklamayla iki kez çalışan butonlar (Gönder, Kaydet, Dallan, Sil, Klonla, Yedekle), yüklenme göstergesi olmayan uzun işlemler, arama kutularında eksik temizleme (`✕`) butonları, boş arama sonuçları ve `BackHandler` tutarsızlıkları.
3. **Gizli Mantık, State & Sızıntı Hataları:** `remember(bot.id)` eksikliği yüzünden bot değiştirince ekranda kalan eski dialog/taslak/arama durumları, silme/sıfırlama sonrası DB'de kalan sahipsiz (orphan) kayıtlar, kapatılmayan `MediaPlayer`/`Bitmap`/`InputStream` kaynakları ve yakalanmayan JSON/boş metin/sınır değer çökmeleri.
4. **Performans & Recomposition Avı:** Her streaming token'ında tüm mesaj listesini veya ağır `Regex`/`DateFormatter` nesnelerini yeniden üreten sıcak döngüleri `remember`/`derivedStateOf`/`companion object` sabitlerine çek.

---

## BÖLÜM 16 — TESLİM ÖNCESİ ZORUNLU ÖZ-DENETİM VE HIZLI DERLEME RAPORU

> **Hatırlatma:** Hiçbir test yazma ve `./gradlew test*` çalıştırma.

Teslim etmeden önce gerçek kod üzerinden doğrula:
1. [ ] `StreamingTextSanitizer` + `ProtocolTagStripper` + DB kapısı + UI son filtresi `%100 sıfır [[STATE_JSON]]` sızıntısı sağlıyor mu?
2. [ ] Streaming aktif akarken `callTimeout` ile kesilmiyor, `maxOutputTokens`/`max_tokens` gönderiliyor, erken kopma başarılı sayılmıyor ve `MAX_TOKENS`/kopma durumunda 1 seferlik dikişsiz tamamlama (veya `Devamını Tamamla` butonu) çalışıyor mu?
3. [ ] `KEY_TOKEN_COUNTER` ve `KEY_MEMORY_TIMELINE` varsayılan kapalı (`false`) ve Ayarlar'dan anında açılıp kapanabiliyor mu?
4. [ ] AI destekli zaman algısı + `StoryTimeSkipSimulator` (sert abartı sınırlarıyla) + Evren/Karakter duygu motoru + canlı Oto Karakter (önem puanlama + 4 tablolu soyadı senkronizasyonu) eksiksiz çalışıyor mu?
5. [ ] 4 katmanlı sınırsız hafıza, Neural Vault (`NEV/ERM/ORE`, `:::`, `#247`, `snake_case`, özne), Anılar (dev boş mor kutu, robotik şablon, POV), Zaman Çizelgesi (Gün 1 sahte eşikleri, kompakt tasarım) tamamen onarıldı mı?
6. [ ] RP Stüdyo (`*Eylem*`/`"Diyalog"`/`(OOC)`, makrolar, sesli giriş), Persona Profilleri, TTS 2.0 (Duraklat/Devam + mini çubuk), çok kelimeli Türkçe Lorebook, API sağlık rozetleri ve Sihirbaz taslak koruması eksiksiz bağlandı mı?
7. [ ] Paralel Evren Dallanma (`forkConversationAtMessage` + `ChatBranchTreeModal`), Evrensel Linkten Bot İçe Aktarma (`BotLinkImporter` + `Paylaş → Asroda`), Hikâye Roman Dışa Aktarma ve Türkçe sohbet içi arama eksiksiz çalışıyor mu?
8. [ ] Yeni AI mesajı başından okunuyor, mesaj düzenlemede klavye konumu sabit kalıyor ve `BotSettingsModal` kesilen butonları temizlendi mi?
9. [ ] **Proaktif Hata Avı Raporu:** Promptta açıkça yazmadığı hâlde kod tabanında kendin bulup düzelttiğin tüm ek tasarım, konfor ve mantık hatalarını dosya + bileşen adıyla ayrı bir listede raporladın mı?
10. [ ] `./gradlew :app:compileDebugKotlin` **BUILD SUCCESSFUL** (0 hata) verdi mi?