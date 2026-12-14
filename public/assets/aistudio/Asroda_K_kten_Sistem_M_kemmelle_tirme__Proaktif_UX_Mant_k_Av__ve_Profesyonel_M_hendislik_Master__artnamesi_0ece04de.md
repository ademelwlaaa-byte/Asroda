# 🏆 ASRODA (EMOCHI) — KÖKTEN SİSTEM MÜKELLEŞTİRME, AI ZAMAN SİMÜLASYONU, PROAKTİF HATA AVI VE PROFESYONEL UX MASTER ŞARTNAMESİ

---

## BÖLÜM 0 — KESİN MÜHENDİSLİK ANAYASASI (İHLAL EDİLEMEZ EMİRLER)

Bu görev yüzeysel bir yama, acele bir düzeltme veya "sadece listedekileri yapıp çıkma" işi değildir. Uygulamanın tüm canlı sohbet motorlarını ve kullanıcı deneyimini **kâğıt üzerinde değil, gerçek günlük kullanımda AAA kalitesinde** çalışır hâle getiren, baştan sona derinlemesine araştırma ve mühendislik gerektiren bir büyük revizyondur.

1. **ASLA BASİTE KAÇMA (ZERO-SHORTCUT MANDATE):**
   - "Yaptım bitti", tek satırlık kırılgan regex hilesi, `TODO`, boş fallback, sahte sabit değer, yarım bırakılmış UI bağlantısı veya yüzeysel prompt yaması **KESİNLİKLE YASAKTIR**.
   - Her sistemi tasarlarken **önünü, arkasını, ilk çalışmasını, uzun sohbetteki (500+ mesaj) davranışını, hata/timeout durumunu, geri almasını (`rewind`/`regenerate`) ve dallanmasını (`fork`)** uçtan uca düşünerek eksiksiz kodla.
   - Herhangi bir dosyayı düzenlemeden önce o sisteme dokunan **tüm Repository, Manager, Engine, DAO, ViewModel, Composable ve eski DB kayıt formatlarını** baştan sona oku; bir yeri düzeltirken başka bir yeri bozma.
2. **SADECE PROMPTLA YETİNME — ARAŞTIRA ARAŞTIRA TÜM HATALARI BUL (PROACTIVE AUDIT MANDATE):**
   - Bu belgede listelenen hatalar yalnızca buzdağının görünen kısmıdır.
   - **Zorunlu Görev:** Yalnızca burada yazanları düzeltmekle kalma; `ui/screens/`, `ui/components/`, `ui/viewmodel/`, `data/repository/`, `data/managers/` ve `util/` klasörlerini **aktif olarak tara** ve henüz fark edilmemiş tüm **kullanıcı konforu sorunlarını, mantık çatlaklarını ve basit/amatör tasarım hatalarını** bizzat tespit edip profesyonelce düzelt (detaylı av listesi: **Bölüm 9**).
3. **ÖLÜ YOLLARI CANLANDIR, SESSİZ HATALARI BİTİR:**
   - Kodda tanımlı olup canlı sohbette hiç çağrılmayan, yanlış koşul/gate yüzünden atlanan, `catch (e: Exception) {}` ile sessizce yutulan veya zayıf/hızlı modellerde kırılan tüm mekanizmaları tespit edip gerçek çalışma akışına bağla.
   - Kullanıcıya görünen her metin, başlık, rozet, anı, duygu ve uyarı **%100 doğal, insan okunur, doğru Türkçe** olacak. `snake_case`, ham `#ID`, ham `:::`, ham `[[STATE_JSON]]` veya robotik sistem şablonu cümleleri kullanıcıya **ASLA** görünmeyecek.
4. **TEST KOŞMA YASAĞI (ŞU AN İÇİN):**
   - **ŞU AN HİÇBİR BÖLÜM İÇİN UNIT/INSTRUMENTATION TEST YAZMA VE `./gradlew test*` KOŞMA.**
   - Tüm zamanını ve dikkatini derin kod incelemesine, proaktif hata avına, gerçek çalışma anı mantık/edge-case çözümüne ve UI/UX mükemmelliğine harca.
   - Final doğrulaması olarak yalnızca `./gradlew :app:compileDebugKotlin` çalıştır ve **0 hata** ile derlendiğini doğrula.
5. **VERİ VE EŞZAMANLILIK GÜVENLİĞİ:**
   - `fallbackToDestructiveMigration` KESİNLİKLE yasak. Mevcut kullanıcı verileri %100 korunacak.
   - `CancellationException` hiçbir `try/catch` bloğunda yutulmayacak.
   - Arka plan yazımları bot bazlı `Mutex` + `generationToken` ile korunacak; geri sarılmış veya yeniden üretilmiş turun verisi veritabanına asla sızmayacak.

---

## BÖLÜM 1 — SOHBET ÜST ROZETLERİ (VARSAYILAN KAPALI + AYARLAR KONTROLÜ)

### Sorun
Sohbet ekranının üstündeki **Token Sayacı (`0 / 128.0K`)** ve **Zaman Çizelgesi** butonları varsayılan olarak açık geliyor, sohbet alanını daraltıyor ve ilk açılışta `0 / 128.0K` gibi ölü bir değer gösteriyor.

### Kesin Uygulama
1. **`AppFeatureFlags.kt`:**
   - `DEFAULTS` içinde `KEY_TOKEN_COUNTER to false` ve `KEY_MEMORY_TIMELINE to false` yap (**varsayılan olarak KAPALI**).
   - Daha önce varsayılan `true` yüzünden açık kalmış mevcut kurulumlar için tek seferlik güvenli geçiş bayrağı ekle (`prefs_chat_top_pills_default_off_v2`): kullanıcı bu anahtarları kendi eliyle değiştirmediyse başlangıçta `false` olarak sıfırlansın.
2. **Ayarlar Entegrasyonu (`GlobalSettingsModal.kt` & `FeatureFlagsPanel.kt`):**
   - Hem `GlobalSettingsModal` (Sohbet / Görünüm bölümü) hem `FeatureFlagsPanel` içinde bu iki buton için net Türkçe açma/kapama anahtarı bulunsun:
     - **Bağlam / Token Sayacını Göster** (`KEY_TOKEN_COUNTER`, varsayılan: Kapalı)
     - **Zaman Çizelgesi Kısayolunu Göster** (`KEY_MEMORY_TIMELINE`, varsayılan: Kapalı)
   - Değişiklikler `StateFlow` üzerinden anında (uygulamayı yeniden başlatmadan) `ChatScreen` / `ChatTopBar` üzerinde yansısın.
3. **Canlı Token Hesabı (Kullanıcı Açtığında):**
   - `bot.totalPromptTokens == 0L` iken `0 / 128.0K` göstermesin; aktif mesajlar + sistem promptu + aktif hafıza bloğundan anlık tahmini bağlam token'ını hesaplayıp (`~1.8K / 128K`) göstersin.

---

## BÖLÜM 2 — ZAMAN ALGISI MOTORU & AI DESTEKLİ ZAMAN ATLAMASI SİMÜLASYONU (3 AY / 6 AY / 1 YIL)

### Sorun
Mevcut zaman algısı canlı sohbette neredeyse kör:
- OOC zaman atlamaları (`(3 ay geçsin)`, `(ertesi sabah olsun)`) parantez filtresiyle siliniyor.
- Edebi zaman geçişleri (*"güneş ufukta kaybolurken sokak lambaları yandı"*, *"kış yerini bahara bıraktığında"*) kaçıyor.
- `Gece → Sabah` doğal gün devri yapılmıyor.
- `SystemPromptBuilder.kt` tarih yoksa boş `[ZAMAN VE TAKVİM]:` satırı basıyor.
- **3 ay gibi uzun bir zaman atlamasında AI hiçbir şeyi simüle etmiyor** — yalnızca ana botun öfkesini kaba formülle düşürüp tüm yan karakterleri 3 ay öncesinde donduruyor.

### Kesin Uygulama

#### 1. Tek Otoriter Hikâye Saati & Net 6'lı Dilim (`TimePerception.kt` & `SystemPromptBuilder.kt`)
- 6 sıralı gün dilimi: `sabah (0)` → `öğle (1)` → `ikindi (2)` → `akşam (3)` → `gece (4)` → `gece_yarısı (5)`.
- **Doğal Gün Devri:** Önceki `sceneTime` `gece` veya `gece_yarısı` iken yeni sahne `sabah` veya `öğle` olduğunda, model `days_delta = 0` dese bile `storyDayCounter` otomatik **`+1`** artsın ve `storyCalendarDate` 1 gün ilerlesin.
- **Sistem Promptunda Net Zaman Çıpası (`SystemPromptBuilder.kt`):**
  - Boş `[ZAMAN VE TAKVİM]:` satırını kaldır; her turda net, çakışmasız tek blok ver:
    ```text
    [AKTİF HİKÂYE ZAMANI]
    - Gün #{storyDayCounter} • Vakit: {prettySceneTime} {varsa • Tarih: storyCalendarDate}
    - Kural: Işık, hava, mekân kalabalığı ve karakter rutinlerini bu vakte uygun yaz.
    - Sahne fiilen ileri sararsa [[STATE_JSON]] içinde "scene_time" ve gerekirse "skip" alanını güncelle.
    ```
  - Gerçek dünya telefon saati (`realWorldGap`) hikâye takvimini **ASLA** değiştirmez; yalnızca ayrı bağlam notu olarak kalır.

#### 2. 3 Katmanlı Hibrit Zaman Algılama (Çifte Toplama Korumalı)
- **Katman 1 — Açık Kullanıcı Zaman Komutu (En Yüksek Öncelik):**
  - `PAREN_REGEX` parantezleri silmeden **önce** `parseExplicitUserTimeJump(userText)` çalıştır: `(3 ay geçsin)`, `[2 hafta sonra]`, `(ertesi sabah olsun)`, `*1 yıl sonra*` gibi açık kullanıcı yönlendirmelerini kesin yakala.
- **Katman 2 — Ana AI `[[STATE_JSON]]` + Birleşik Ufak AI `"time_update"`:**
  - Tur sonu çalışan birleşik `UtilityAiCoordinator` JSON şemasına ek API maliyeti yaratmadan `"time_update"` nesnesi ekle:
    ```json
    "time_update": {
      "changed": true,
      "days_delta": 90,
      "new_scene_time": "sabah",
      "is_flashback_or_future_plan": false,
      "confidence": 0.92,
      "reason": "Anlatıda 3 ay geçtiği açıkça belirtildi"
    }
    ```
  - Ufak AI edebi zaman geçişlerini yakalar; ancak **flashback/anı/rüya** (*"5 yıl önce..."*, *"çocukken..."*, *"dün gece ne olmuştu?"*) ve **henüz gerçekleşmemiş gelecek planı/vaadi** (*"yarın buluşuruz"*, *"3 ay sonra görüşürüz"*, *"akşam ararım"*) ifadelerini **kesinlikle reddeder** (`changed = false`).
  - Aynı turda hem Katman 1 hem Katman 2 çalışıp zamanı iki kez ilerletmesin (`turnTimeAlreadyAdvanced` kilidi).
- **Katman 3 — Geliştirilmiş Yerel Yedek & Sanity Clamp:**
  - Ufak AI çevrimdışı/devre kesicideyse yerel Türkçe ayrıştırıcı devreye girer (`ertesi sabah`, `bir mevsim sonra`, `N gün/hafta/ay sonra`, `güneş batarken`, `gece çöktüğünde`).
  - **Güvenlik Kelepçesi:** Negatif `days_delta` reddedilir; metinde açıkça `"hafta/ay/yıl/mevsim"` geçmiyorsa tek turda `days_delta > 7` olamaz.
  - **Donma Önleyici:** Aynı vakitte 8+ tam tur (16 mesaj) kesintisiz geçildiyse bir sonraki Ufak AI analizine hafif ipucu ver (*"8 turdur aynı dilimdeyiz; sahne akışına uygunsa vaktin ilerleyip ilerlemediğini değerlendir"*).

#### 3. AI Destekli Uzun Zaman Atlama Simülatörü (`StoryTimeSkipSimulator.kt` — `deltaDays >= 3`)
Hikâyede **3 gün veya daha uzun** bir zaman atlaması olduğunda (ör. **1 hafta, 1 ay, 3 ay, 1 yıl**), kuru matematiksel decay ile yetinme; gerçek bir **AI Zaman Simülasyonu** çalıştır:
- **Çağrı:** `StoryTimeSkipSimulator.simulateElapsedTime(...)` (`ExecutionMode.UTILITY`, `maxTokens = 600`, `timeoutMs = 10_000L`).
- **Girdiler:** Atlanan süre (`90 gün / 3 ay`), `Gün #X → Gün #Y`, senaryo, `storyNotes`, en önemli 10 Neural Vault gerçeği, açık kırgınlıklar (`pending_reappraisals`), ana bot + sahnedeki/önemli en fazla **6 yan karakterin** mevcut duygu/ilişki puanları, atlamadan hemen önceki son 3 mesajın duygusal bağlamı (*barıştılar mı, kavgalı mı ayrıldılar, birlikte mi kaldılar?*).
- **JSON Çıktısı (%100 Doğal Türkçe):**
  ```json
  {
    "elapsed_summary": "Geçen 3 ayda yaşananların 2-4 cümlelik tutarlı, abartısız Türkçe özeti",
    "world_changes": ["Somut gelişme 1", "Somut gelişme 2"],
    "main_emotion_shift": {
      "affection_delta": 6,
      "trust_delta": 8,
      "anger_delta": -14,
      "sadness_delta": -8,
      "resentment_delta": -10,
      "dominant_emotion": "özlem ve sakin güven",
      "reason": "Sakin geçen 3 ay aradaki gerilimi yumuşattı"
    },
    "cast_shifts": [
      {
        "name": "Wednesday Addams",
        "affection_delta": 4,
        "trust_delta": 6,
        "mood": "temkinli saygı",
        "note": "3 ay boyunca Aiden'ın okul yönetimini yakından izledi"
      }
    ]
  }
  ```
- **SERT ABARTI KORUMASI (KOTLİN KATMANINDA DEĞİŞTİRİLEMEZ CLAMP):**
  - `3–13 gün`: `affection/trust` maks `±6`, `anger/sadness/resentment` maks `±12`.
  - `14–60 gün`: `affection/trust` maks `±12`, `anger/sadness/resentment` maks `±20`.
  - `61+ gün` (3 ay – 1 yıl): `affection/trust` maks `±18`, `anger/sadness/resentment` maks `±28`.
  - **Psikolojik Tutarlılık Kalkanı:** Atlama öncesi çözümsüz ağır ihanet veya `trust < 25` varsa ve karakterler ayrı kaldıysa AI asla `+18 sevgi` sıçraması yapamaz; öfke hafif soğuyabilir ama mesafe korunur.
- **Atomik Uygulama & Geri Alma (Önü-Arkası Tam):**
  1. Ana botun `EmotionState` + tüm ilgili yan karakterlerin `CharacterEmotionEntity` kayıtları güncellenir.
  2. `elapsed_summary` + `world_changes` sonraki turun sistem promptuna `[GEÇEN SÜRE SİMÜLASYONU]` olarak enjekte edilir ve Gizli RAG + `storyNotes`'a işlenir.
  3. Ana bot + yan karakter yaşları, `pending_reappraisals` olgunlaşması ve rutin gün anahtarları güncellenir.
  4. `TurnRollbackSnapshotEntity` simülasyon öncesi tüm durumları saklar; kullanıcı o mesajı geri sarar veya yeniden oluşturursa 3 aylık simülasyonun tüm etkileri **%100 temiz geri alınır**.
  5. Ufak AI çevrimdışıysa yerel `applyNaturalEmotionalDecayWithNote` hem ana bota hem yan karakterlere uygulanır.

---

## BÖLÜM 3 — ÜST DÜZEY OTO KARAKTER MOTORU (CANLI BAĞLANTI + AKILLI ÖNEM YARGICI + 4 TABLO SENKRONİZASYONU)

### Sorun
- `CastMemberManager.detectAndRegisterCastMembers` canlı sohbet akışında **HİÇ ÇAĞRILMIYOR** (ölü kod).
- Çalışsa bile mevcut basit eşleştirme yeterince akıllı değil: önemli karakterleri kaçırırken `garson`, `koruma`, `maskeli saldırgan`, `konsey üyesi`, mekân/güç adları gibi figüranları kadroya sokuyor; önce `"Marie"` veya `"Ali"` diye kaydedilen karakterin soyadı/unvanı (`"Marie Vance"`, `"Ali Yılmaz"`) sonradan çıkınca mevcut kartı güncellemiyor.

### Kesin Uygulama (Profesyonel 3 Aşamalı Karakter Zekâsı)
1. **Canlı Sohbete Kesin Bağlantı (`EmochiRepository` / `UtilityAiCoordinator`):**
   - Her sohbet turu tamamlandığında (ana yanıtı bloklamadan, bot bazlı `Mutex` içinde):
     - **Aşama A (Anlık Yerel + Diyalog Tarayıcı):** Hem `userText` hem `aiReply` birlikte taranır. `STRIP_DQ_REGEX` tırnak içi konuşmaları silmeden **önce** Türkçe kendini tanıtma ve soyad/unvan kalıplarını (`"Ben <Ad> <Soyad>"`, `"Adım <Ad> <Soyad>"`, `"<Ad>'(in|ın|un|ün|nin|nın) soyadı <Soyad>"`, `"Bana <Unvan> <Ad> derler"`) yakalar.
     - **Aşama B (Anlatısal Önem Puanlama Motoru — `CastSignificanceScorer`):**
       - Her aday `0..100` puan alır; otomatik kadroya doğrudan girmek için eşik **`>= 65`**:
         - Doğrudan diyalog satırı (`"..." dedi <Ad>`, `<Ad>: "..."`) → **+35**
         - Kullanıcı mesajında doğrudan hitap veya tanıtım (`"Marie'ye sarıldım"`, `"Kardeşim Kerem"`) → **+30**
         - Açık akrabalık/unvan/rol bağı (`müdire`, `vasisi`, `antikacı Slater`, `komiser`, `sevgilisi`, `düşmanı`) → **+25**
         - Olay örgüsünde yüksek etkili eylem (kurtardı, pusu kurdu, itiraf etti, ihanet etti, yardım etti) → **+20**
         - 2 veya daha fazla farklı turda tekrar geçmesi → **+30**
       - **Sert Eleyiciler (ASLA KADROYA GİREMEZ):**
         - İsimsiz/sıfatlı figüranlar: `garson`, `taksici`, `şoför`, `koruma`, `gardiyan`, `bekçi`, `kasiyer`, `hemşire`, `polis`, `asker`, `maskeli saldırgan`, `konsey üyesi`, `öğrenci`, `müşteri`, `adam`, `kadın`, `çocuk`, `ses`, `gölge`, `kalabalık`.
         - Mekânlar, okullar, kurumlar, eşyalar, güç/form adları: `Nevermore`, `Ana Malikane`, `Üçüncü Form`, `Kırmızı Gözler`, `Konsey`, `Galata`, `İstanbul`, vb.
         - Yalnızca benzetme/metafor olarak anılan gerçek dünya ünlüleri veya sahneye hiç girmeyen uzak isimler.
     - **Aşama C (Aday Bekleme Havuzu — `pendingCastMentions`):**
       - İlk geçişte puanı `35..64` arasında kalan belirsiz özel isimler hemen kadroya gömülmez; bot bazlı hafif `pendingCastMentions` havuzunda tutulur. 2. kez sahnede geçip etkileşime girdiği anda puanı eşiği aşar ve **anında kadroya terfi eder**.
2. **Birleşik Ufak AI Kadro & Güncelleme Yargıcı (`cast_new` + `cast_updates`):**
   - `shouldInvokeMicroAiCastExtraction` gate'i artık yalnızca bilinmeyen kelimelere değil, **bilinen tek kelimeli bir karakterin yanında yeni bir büyük harfli kelime/soyadı/unvan geçmesine** de `true` dönsün.
   - Ufak AI şeması:
     ```json
     "cast_new": [{"name": "Slater", "role": "Antikacı", "relation": "düşman", "age": 45, "description": "Maskeli saldırganlarla Marie'ye pusu kurdu", "significance": 85}],
     "cast_updates": [{"existing_name": "Marie", "full_name": "Marie Vance", "aliases": ["Vasi Marie"], "role": "Vasi & Koruyucu", "relation": "Aiden'ın vasisi", "age": 42, "note": "Malikane sırlarını saklıyordu"}]
     ```
3. **4 Tabloda Atomik Tam-Ad Yükseltme & Bilgi Grafiği Bağlantısı (`promoteCanonicalNameAcrossTables`):**
   - Mevcut kayıt otomatik veya manuel/şablon olsun; mevcut ad tek kelimeyse (`"Marie"`, `"Ali"`) ve yeni gelen ad onun kesin tam-ad üst kümesiyse (`"Marie Vance"`, `"Ali Yılmaz"`):
     1. **`cast_members`:** `name` tam ada güncellenir, eski tek ad `aliases` listesinde saklanır; boş `role`, `age` (20 varsayılanındaysa) ve `description` zenginleştirilir.
     2. **`character_emotions`:** Eski isimdeki duygu kaydı yeni tam ada taşınır (çift kayıt oluşmaz).
     3. **`entity_relations`:** `WorldStateManager.renameEntityInGraph(botId, oldName, newName)` ile Bilgi Grafiği güncellenir; yeni `relation` varsa otomatik kenar eklenir.
     4. **`memory_facts`:** Eski tek kelimeli `subject` kayıtları yeni tam ada senkronize edilir ki Neural Vault ve RAG aramaları hiç kopmasın.

---

## BÖLÜM 4 — YAŞAYAN VE GERÇEKÇİ DUYGU MOTORU (`EmotionEngine.kt` & `EmochiRepository.kt`)

### Sorun
- Evren modunda tüm ana duygular evren başlığına yazılırken sahnedeki gerçek karakterler (`Larissa Weems %5`, `Wednesday Addams %10`) anlamsız düşük değerlerde donup kalıyor.
- `[[STATE_JSON]]` gelmeyen turlarda duygu motoru tamamen duruyor.
- Yan karakter duyguları doğrudan onlara sarılma/kavga/itiraf anlarında güvenilir güncellenmiyor.

### Kesin Uygulama
1. **Gerçekçi Başlangıç Duygusu (`BaselineEmotion` & `CastMemberManager`):**
   - Nötr tanıdık / okul arkadaşı / müttefik: `affection = 35..50, trust = 35..50`.
   - Şüpheci / soğuk ama düşman olmayan karakter (ör. Wednesday, Larissa Weems): `affection = 25..35, trust = 30..40`.
   - Açık düşman / tehdit (ör. Slater, Crackstone): `affection = 5..15, trust = 5..15`.
   - `Kadro Karakterleri` çiplerinde çıplak anlamsız `%5` yerine anlaşılır bağ/güven göstergesi sun.
2. **Evren Modu (`mode == "universe"`) Sahnedeki Karakter Odaklı Duygu Akışı:**
   - Kullanıcı doğrudan bir karakterle etkileşime girdiğinde (ör. `"Marie'ye sıkıca sarıldım"`), hem `cast_emo` hem de Ufak AI / yerel duygu analizcisi o karakteri (`Marie`) otomatik hedefleyip `CharacterEmotionEntity` kaydını güncellesin.
   - `cast_emo` eşleştirmesinde takma ad (alias) ve kısmi ad (`"Wednesday"` ↔ `"Wednesday Addams"`, `"Marie"` ↔ `"Marie Vance"`) zorunlu olsun; hayalet ikinci duygu kaydı asla açılmasın.
3. **Eksik `[[STATE_JSON]]` Kurtarma Ağı & Psikolojik Tutarlılık:**
   - Ana model `[[STATE_JSON]]` yazmazsa birleşik Ufak AI çağrısındaki opsiyonel `"emotion_fallback"` (çevrimdışıysa yerel `UserSentimentAnalyzer` + yanıt tonu üzerinden konservatif `±1..±4` adım) devreye girsin.
   - `EmotionEngine.enforcePsychologicalConsistencyWithNote` aktif çalışsın (yüksek öfke varken aynı anda yüksek huzur/neşe oluşmasın).
   - **OOC Tam İzolasyonu:** OOC parantez konuşmalarında hiçbir karakterin duygusu, hassas tetikleyicisi veya zorluk çarpanı değişmesin.

---

## BÖLÜM 5 — 4 KATMANLI SINIRSIZ HAFIZA, NEURAL VAULT VE ANILAR KÖKTEN ONARIMI

### Sorunlar (Ekran Görüntülerinden + Koddan)
- **Anılar:** `BotSettingsModal.kt` (~L1777) üst `Row`'da sol `Text`'te `weight(1f)` yok → sağ rozet 1 piksele ezilip kart tepesinde yarım ekranlık **boş mor kutu** yaratıyor; `EmochiRepository.kt` (~L6172) duygusal olgunlaşma çözüldüğünde evren adını karakter gibi yazıp içine ham sistem şablonu basıyor; `snake_case` başlık (`ucuncu_form_uyanis`) ve 3. şahıs kuru özetler çıkıyor; banner sayısı (`17`) ile Vault başlığı (`23`) tutmuyor.
- **Neural Vault:** Sabit kayıt kartında (`NeuralVaultModal.kt` ~L605) uzun kategori rozeti sol başlığı `NEV / ERM / ORE / AKA...` diye dikey 3 harfe eziyor; `pinnedMemory` metninde ham `:::` ayırıcıları görünüyor; otomatik kartlarda ham DB ID (`#247`), `snake_case` (`hyde_kimligi`), yanlış `"hikâye"` öznesi, tekrarlayan `AI OTOMATİK` rozeti ve `48.dp` dev butonlar var.
- **Hafıza Motoru:** Kısa mesajlarda bilgi atlanıyor ve `HYBRID_FAST` boş hafıza gönderiyor; çoklu alanlarda (`güç`, `görev`, `ilişki`, `yara`, `sır`) yeni bilgi eskisini sessizce `supersededBy` yapıp siliyor.

### Kesin Uygulama

#### 1. 4 Katmanlı Optimize & Kısmen Sınırsız Hafıza (`MemoryEngine.kt`, `MemoryRetrievalManager.kt`, `EmochiRepository.kt`)
- **L0 Aktif Pencere:** `>=128K` modellerde `36`, `64K`'da `28`, `<=32K`'da `18` mesaj; özetleme işareti kalıcı (`SharedPreferences`/DB), özetleme sonrası en az `18` mesaj korunur.
- **L1 Sıcak Neural Vault (Görünür, Düzenlenebilir, Silinebilir, `★` Kilitlenebilir):**
  - Kimlik, aile/karakter ilişkileri, sırlar, verilen sözler, net tercihler/fobiler/alerjiler, kalıcı yaralar, özel güçler/eşyalar, büyük hedefler (`tier = core/arc`, `importance >= 6`).
  - **Tekil vs. Çoklu Konu Koruması:** Yalnızca `SINGLE_VALUE_BUCKETS` (`age`, `location`, `residence`, `marital_status`, `outfit_appearance`) otomatik üstüne yazılabilir. `MULTI_VALUE_BUCKETS` (`power_ability`, `mission_plan`, `relationship`, `health_injury`, `secret`, `promise`, `allergy_phobia`) **ASLA** sadece konu eşleşti diye eskiyi ezmez; yalnızca gerçek çelişki varsa günceller. `★` kilitli kayıtlar dokunulmazdır.
  - **Özne Doğruluğu:** Olay belirli bir karaktere aitse özne o karakterin adı (`Marie`, `Tyler Galpin`, `Aiden Blackwood`) olur; `"hikâye"` yalnızca tüm dünyayı kapsayan genel kurallarda kullanılır.
  - **`humanizeTurkishTitle(raw: String)`:** Hem kaydederken hem gösterirken tüm `snake_case` anahtarları (`hyde_kimligi` → `Hyde Kimliği`, `ucuncu_form_uyanis` → `Üçüncü Form Uyanışı`) otomatik temizle.
- **L2 Ilık Gizli Arka Plan RAG (`memory_fragments`):**
  - Sahne detayları (`kıyafet`, `yenen yemek`, `anlık konum/hava`, `ufak ipuçları`, `3..5` önem) Vault'u şişirmeden burada saklanır; konu-önekli upsert ile çelişkili eski detay güncellenir; 3 farklı turda tekrarlanan detay otomatik Vault'a terfi eder.
- **L3 Soğuk Arşiv + Hiyerarşik Saga Özetleri (Sıfır Kalıcı Silme):**
  - Yaşlanan kayıtlar silinmez, `isArchived = true` olur; eski konu açılıp L1/L2'de bulunamazsa `< 15 ms` yerel aramayla Soğuk Arşiv'den ve eski Room mesajlarından geri çağrılıp tekrar ısıtılır. Her 5 checkpoint tek bir **Dönem/Saga Özeti**ne sıkıştırılarak sabit $O(1)$ token bütçesi korunur.
- **Kısa Mesajlarda Amneziyi Bitir (`HYBRID_FAST`):** `"Devam et"`, `"Tamam"`, `"Sarıldım"` gibi kısa mesajlarda bile temel `6 CORE/★` Vault gerçeği + son `2` Yaşanan Anı + son `2` Gizli RAG detayı + son `1` Checkpoint her zaman gönderilsin.

#### 2. Anılar (Living Memory) Sistemi & Arayüzü (`BotSettingsModal.kt` & `EmochiRepository.kt`)
- **Robotik "Duygusal Olgunlaşma" Şablonunu Anılardan Kaldır (`EmochiRepository.kt` ~L6172):** `pending_reappraisal` çözüldüğünde ham trigger cümlesini ve evren adını `Anılar`a basma.
- **Doğru Karakter POV & Doğru Türkçe İyelik Eki:** Evren modunda `povCharacter` **ASLA** evren adı olamaz! Sahnedeki gerçek karakterin adını kullan ve Türkçe ünlü/ünsüz uyumuna göre doğru kesme eki üret (`Marie'nin Gözünden`, `Aiden Blackwood'un Gözünden`, `Wednesday'in Gözünden`).
- **Altın Oran Eşikler (`LivingMemoryPolicy`):** `MIN_SALIENCE = 7`, `MIN_MESSAGE_GAP_STANDARD = 4`, `MIN_MESSAGE_GAP_LANDMARK = 2`, `MIN_REALTIME_COOLDOWN_MS = 30_000L`, `MAX_NEW_MEMORIES_PER_STORY_DAY = 6`, ilk 4 mesajda `lastCount <= 0` muafiyeti. Küratördeki `"%80-85 null"` baskısını kaldırıp dengeli kriter koy.
- **Anı Kartı Düzeni (`BotSettingsModal.kt` ~L1777):**
  - Sol `Text`: `Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis`; sağ rozet: `maxLines = 1, softWrap = false` → dev boş mor kutu %100 biter.
  - Uzun anı metinleri `maxLines = 4, overflow = TextOverflow.Ellipsis` başlasın, karta dokunulunca `animateContentSize` ile açılsın.
  - Her anı kartına kompakt **Düzenle** ve **Sil** aksiyonu ekle; banner sayısını `visibleVaultFacts.size` ile birebir eşitle.

#### 3. Neural Vault Arayüzü (`NeuralVaultModal.kt`)
- **Sabit Kart Düzeni:** Başlığı (`keyTag`) tam genişlik üst satıra (`fillMaxWidth()`, `maxLines = 2`), kategori rozetini (`catTag`) hemen altındaki satıra koy → `NEV/ERM/ORE` harf ezilmesi %100 biter.
- **Ham `:::` Temizliği:** Sabit kayıt gövdesindeki `:::` ayırıcılarını temiz madde işaretlerine (`\n• `) çevir; sabit kayıtlara da **Düzenle** butonu ekle.
- **Otomatik Bilgi Kartları:** Teknik `#247` DB ID'sini ekrandan gizle, başlığı `Özne · Temiz Başlık` biçiminde göster, her karttaki tekrarlayan `AI OTOMATİK` rozetini kaldır (yalnızca `★ Kilitli` / `◈ Aktif Ark` / `⏳ Geçici` gibi anlamlı durum rozeti göster), `48.dp` dev butonları **`34.dp`** şık ikon butonlarına çek.
- **Gizli RAG Sekmesi:** Neural Vault içinde ayrı `Gizli RAG` sekmesi olsun; kullanıcı dilerse tek tıkla **"Vault'a Taşı"** veya **"Sil"** yapabilsin.

---

## BÖLÜM 6 — İLİŞKİ & HİKAYE ZAMAN ÇİZGİSİ REVİZYONU (`ChatOverlays.kt` & `EmochiRepository.kt`)

1. **Sahte Gün 1 Eşiklerini Bitir (`checkAndSaveMilestone`):**
   - Botun başlangıç taban puanı (`baselineVal`) zaten eşiğin üstünde/eşitse (`baselineVal >= def.threshold`) o eşiği veritabanına **HİÇ yazma**.
   - Sayısal eşik yalnızca gerçekten aşağıdan yukarıya geçildiğinde (`prevVal < def.threshold && value >= def.threshold && (messageCount ?: 0) >= 6`) oluşturulsun.
2. **Kompakt Tasarım (`Duygu` Sekmesi):**
   - `Duygu` sekmesi içinde yalnızca **en son 3 önemli anı** (öncelikle `✦ Hikaye Anları`) sıkı, kompakt kartlar olarak göster.
   - Altına tek bir Mor Cam buton koy: **`"Tüm Zaman Çizgisini Gör (N) ›"`** → tıklandığında filtreli (`Tümü / Hikaye Anları / İlişki Eşikleri`) tam kaydırılabilir Mor Cam modalı (`FullMilestoneTimelineDialog`) açılsın.

---

## BÖLÜM 7 — `[[STATE_JSON]]` 4 KATMANLI KALKAN, `UtilityAiCoordinator` VE YENİDEN OLUŞTURMA MANTIK HATALARI

1. **`[[STATE_JSON]]` 4 Katmanlı Sıfır Sızıntı Kalkanı:**
   - **Katman 1 (`StreamingTextSanitizer.kt`):** `[` / `<` / `` ``` `` görüldüğünde `24` karakterlik lookahead tamponu aç; `[[STATE_JSON`, `[CHARACTER_EMOTION`, `<think>`, `<reasoning>` veya protokol anahtarlı ham JSON'u ekrana tek karakter bile sızdırma.
   - **Katman 2 (`cleanEmotionTags` & `ResponseSanitizer.kt`):** Kapanmamış, bozuk veya kod bloğu içindeki tüm protokol bloklarını temizle.
   - **Katman 3 (DB Yazım Kapısı) & Katman 4 (UI Son Filtresi):** `ChatMessageBubbles.kt` içinde render öncesi `remember` süzgeci uygula (eski DB kayıtları bile temiz görünsün).
2. **`UtilityAiCoordinator.kt` Eşzamanlılık & Devre Kesici:**
   - Bot bazlı `Mutex` + `generationToken: AtomicLong` + `pendingTurnBuffer` (turn coalescing).
   - `rewind`, `edit`, `regenerate` anında `invalidateBot(botId)` ile eski işi iptal et (hayalet yazım sıfır).
   - Art arda 3 başarısız/timeout çağrıda 60 sn devre kesici açıp yerel motora geç.
3. **Yeniden Oluşturma & Sürüm Geçişi (`‹ 1 / 2 ›`):**
   - İlk yanıt (`versionIndex = 0`) daima korunur; akış hata/iptal olursa boş/yarım sürüm değil önceki sağlam sürüm geri gelir.
   - Sürüm değiştirildiğinde yalnızca metin değil `postBotEmotionJson`, `postStoryDayCounter`, `postSceneTime` ve yan karakter duygu anlık görüntüsü de atomik geri yüklenir.
   - `_isSending == true` iken sürüm değiştirme/yeniden oluşturma/düzenleme butonları kilitli olur.

---

## BÖLÜM 8 — KULLANICI KONFORU, SCROLL / KLAVYE MANTIĞI VE PROFESYONEL UI CİLASI

1. **Yeni Mesaj Gelince Başından Okuma Konforu (`ChatScreen.kt` & `ChatScrollPolicy.kt`):**
   - Kullanıcı mesaj gönderdiğinde listeyi yeni kullanıcı mesajına ve hemen altında başlayan AI mesajının **başlangıç (üst) satırına** hizala.
   - AI yanıtı uzadıkça ve tamamlandığında ekranı **ASLA zorla en alta sürükleme**; kullanıcı yanıtı başından sakin sakin okusun, isterse kendisi aşağı kaydırsın veya sağ alttaki kompakt Mor Cam `↓` butonuna bassın.
2. **Mesaj Düzenleme Ekran Konumu & Klavye Konforu (`ChatScreen.kt` & `ChatOverlays.kt`):**
   - `editingMessageId != null` iken klavye açılma (`isImeVisible`) efektinin `scrollToItem(totalItems - 1)` yapmasını **KESİN OLARAK ENGELLE**.
   - Düzenlenen mesajı klavyenin hemen üstünde sabit tut (veya `imePadding()` destekli odaklı Mor Cam düzenleme penceresiyle arka plan listesini 1 piksel bile kaydırmadan düzenlet).
3. **Kesilen Yazıların Temizlenmesi (`BotSettingsModal.kt`):**
   - Alt 3 hızlı aksiyon kartındaki `Sistem Pr...`, `Yedek & K...`, `Sahneyi yen...` kırpılmalarını tamamen çöz (`Prompt` / `Canlı yönerge`, `Yedekle` / `Klon & aktar`, `Sıfırla` / `Sahneyi temizle`).
   - Duygu Stüdyosu butonundaki `Gelişmiş Duygu & Yan Karakter Stüdyosunu Aç (...` kırpılmasını düzelt (`✦ Duygu & Kadro Stüdyosu (N Karakter) ›`, `maxLines = 1`).
4. **Paralel Yanıt Öncesi Hazırlık (`prepareNarrativeTurnContext`):**
   - Bağımsız **RAG**, **Duygu Analizi**, **Lorebook** ve **Meta/Rutin** sorgularını `coroutineScope` içinde **paralel (`async`)** çalıştırarak ilk kelime (TTFT) gecikmesini ~%50 düşür.

---

## BÖLÜM 9 — PROAKTİF DERİN ARAŞTIRMA & HATA AVI (SADECE PROMPTLA YETİNME — HER ŞEYİ KENDİN BUL!)

> **🔍 ZORUNLU ARAŞTIRMA GÖREVİ:**
> Yukarıdaki 8 bölümü bitirdikten sonra **DURMA**. Projenin tüm sohbet, ayar, modal ve veri katmanlarını (`ChatScreen.kt`, `ChatTopBar.kt`, `ChatInputDock.kt`, `ChatMessageBubbles.kt`, `ChatOverlays.kt`, `BotSettingsModal.kt`, `GlobalSettingsModal.kt`, `NeuralVaultModal.kt`, `CharacterEmotionControlModal.kt`, `LorebookManagerModal.kt`, `CreateBotWizardScreen.kt`, `BotListScreen.kt`, `EmochiViewModel.kt`, `EmochiRepository.kt`) aktif olarak tarayıp **bu promptta açıkça yazılmamış olsa bile** gerçek kullanıcıyı rahatsız eden şu 4 kategorideki tüm hataları bizzat bul ve profesyonelce düzelt:

### Av Kategorisi A — Temel Tasarım & Layout Hataları (Basic Design Audit)
1. **Dar Ekran (`360dp`) Kırpılma & Ezilme Avı:**
   - Tüm `Row` bileşenlerini tara: sol metinde `Modifier.weight(1f)` eksik olup sağdaki rozeti/butonu ezen veya tam tersi uzun rozet yüzünden sol metni dikey harflere kıran her `Row`'u düzelt.
   - `...` ile anlamsız kesilen buton, sekme, kart başlığı ve alt açıklamaları bulup net ve tam sığan Türkçe etiketlere/layout'a kavuştur.
2. **Klavye (`IME`) & Sistem Çubuğu (`statusBarsPadding` / `navigationBarsPadding`) Çakışmaları:**
   - Tüm modallarda ve alt sheet'lerde (`BotSettingsModal`, `GlobalSettingsModal`, `NeuralVaultModal`, `LorebookManagerModal`, `CreateBotWizardScreen`, `CharacterEmotionControlModal`) metin kutusuna tıklayınca klavyenin `Kaydet` butonunu veya yazılan alanı kapatıp kapatmadığını denetle ve `imePadding()` ile garantiye al.
3. **Kontrast, Okunabilirlik & Dokunma Alanı:**
   - Parlak/desenli Mor Cam arka planlarda düşük kontrastlı kalan yazıları, `32.dp` altındaki tıklaması zor küçük ikon butonlarını ve üst üste binen gölge/kenarlıkları temizle.
4. **Bozuk Veri / Ham Teknik Metin Sızıntısı Avı:**
   - Kullanıcıya görünen her ekranda `snake_case`, İngilizce kalan sabit etiketler, `null` / `"null"` stringleri, ham `:::` / `|||` / `JSON` parçaları veya tutarsız sayaçlar (ör. sekme başlığında `Anılar (3)` yazıp içeride 2 veya 4 kart çıkması) varsa hepsini temizle.

### Av Kategorisi B — Kullanıcı Konforu (UX Friction) Hataları
1. **Beklenmedik Scroll Zıplamaları & Odak Kayıpları:**
   - Sohbet açılışında, mesaj silmede, sürüm değiştirmede, arama sonuçlarına gitmede, TTS açıp kapatmada veya klavye inip kalktığında listenin gereksiz yere zıpladığı her yeri yakalayıp sabitle.
2. **Çift Tıklama (Double-Tap) & Yarış Durumu Koruması:**
   - Gönder, Yeniden Oluştur, Dallan, Kaydet, Sil, Klonla, İçe Aktar butonlarına hızla 2 kez basıldığında çift kayıt/çift API isteği oluşturan tüm aksiyonlara kilit/debounce koy.
3. **Yükleme, Boş Durum ve Hata Geri Bildirimi:**
   - Uzun süren işlemlerde (AI yanıtı, zaman simülasyonu, link okuma, yedek alma, özetleme) kullanıcının "dondu mu?" hissine kapılmaması için net, zarif ilerleme göstergesi ve iptal/geri dönüş yolu olduğundan emin ol.
   - Teknik stacktrace veya ham İngilizce HTTP hataları (`SocketTimeoutException`, `HTTP 429`) yerine her yerde anlaşılır, yol gösterici Türkçe uyarı göster.
4. **Geri Tuşu (`BackHandler`) ve Modal Kapanma Tutarlılığı:**
   - Açık bir arama çubuğu, mesaj düzenleme modu, alt sheet veya modal varken Android geri tuşuna basıldığında uygulamanın sohbetten çıkması yerine önce aktif panelin/düzenlemenin temiz kapanmasını sağla.

### Av Kategorisi C — Gizli Mantık & Durum Senkronizasyonu (Logic Audit)
1. **Stale State / Önbellek Tutarsızlığı:**
   - Kullanıcı Neural Vault'tan bir kaydı sildiğinde, Anı düzenlediğinde, Kadro'dan karakter sildiğinde veya Lorebook değiştirdiğinde ilgili RAM önbelleklerinin (`invalidateMemoryCaches` vb.) anında temizlendiğini doğrula.
2. **Sohbet Silme / Sıfırlama / Geri Sarma Artıkları:**
   - Bir bot sıfırlandığında veya silindiğinde ona bağlı `memory_facts`, `memory_fragments`, `memory_events`, `memory_checkpoints`, `cast_members`, `character_emotions`, `entity_relations`, `milestones`, `pending_reappraisals`, `message_versions` ve `TurnRollbackSnapshotEntity` tablolarında sahipsiz artık (orphan) kayıt kalmadığını kontrol et.
3. **Tekilleştirme ve Sınır Değer (Edge-Case) Korumaları:**
   - Boş mesaj, sadece boşluk/emoji, çok uzun (10.000+ karakter) yapıştırılmış metin, 0 mesajlı yeni bot, 0 yan karakterli bot, ağ bağlantısı yokken gönderme ve akış yarıda kesildiğinde (`Stop`) yarım kalan balonun düzgün kurtarılmasını denetle.

### Av Kategorisi D — Performans & Gereksiz Recomposition Avı
- `ChatScreen` ve `ChatMessageBubbles` içinde her streaming token'ında tüm mesaj listesini veya ağır `Regex` / `DateFormatter` nesnelerini yeniden oluşturan sıcak döngüleri tespit edip `remember` / `derivedStateOf` / `companion object` sabitlerine çek.

---

## BÖLÜM 10 — TESLİM ÖNCESİ ZORUNLU ÖZ-DENETİM VE DERLEME RAPORU

> **Hatırlatma:** Test yazma ve `./gradlew test*` çalıştırma.

Teslim etmeden önce şu kontrolleri gerçek kod üzerinde tek tek doğrula:
1. [ ] `KEY_TOKEN_COUNTER` ve `KEY_MEMORY_TIMELINE` varsayılan kapalı (`false`) ve Ayarlar'dan anında açılıp kapanabiliyor mu?
2. [ ] 3 aylık zaman atlamasında `StoryTimeSkipSimulator` çalışıyor, sert abartı sınırlarını koruyor, hem ana botu hem yan karakterleri güncelliyor, sonraki tura `[GEÇEN SÜRE SİMÜLASYONU]` veriyor ve `rewind` yapınca eksiksiz geri alınıyor mu?
3. [ ] `detectAndRegisterCastMembers` + `CastSignificanceScorer` + `pendingCastMentions` + Ufak AI `cast_new`/`cast_updates` canlı sohbette çalışıyor, figüranları eliyor ve soyadı yükseltmesini 4 tabloda senkronize ediyor mu?
4. [ ] Evren modunda sahnedeki gerçek karakterlerin duyguları güncelleniyor ve `[[STATE_JSON]]` olmadan bile duygu sistemi donmuyor mu?
5. [ ] `Anılar` sekmesindeki dev boş kutu, robotik `Duygusal Olgunlaşma` kaydı ve `ucuncu_form_uyanis` tamamen düzeltildi mi?
6. [ ] `Neural Vault`'taki `NEV/ERM/ORE` ezilmesi, ham `:::` sızıntısı, `#247`, `hyde_kimligi`, `"hikâye"` öznesi ve `48.dp` buton kalabalığı tamamen düzeltildi mi?
7. [ ] `İlişki & Hikaye Zaman Çizgisi` Gün 1 sahte eşiklerini üretmiyor ve `Duygu` sekmesinde kompakt (son 3 + modal) görünüyor mu?
8. [ ] Yeni AI mesajı gelince ekran mesajın **başlangıcında** kalıyor ve **Düzenle**'ye basınca klavye açıldığında ekran düzenlenen mesajda sabit duruyor mu?
9. [ ] `BotSettingsModal` altındaki 3 buton ve Duygu Stüdyosu butonu `360dp` ekranda sıfır `...` kesilmesiyle görünüyor mu?
10. [ ] **Bölüm 9 (Proaktif Hata Avı)** kapsamında promptta yazmayan ama kod tabanında bizzat tespit edip düzelttiğin ek tasarım, konfor ve mantık hatalarını kısa ve net bir liste hâlinde raporladın mı?
11. [ ] `./gradlew :app:compileDebugKotlin` **BUILD SUCCESSFUL** (0 hata) verdi mi?