# 🛠️ ASRODA (EMOCHI) — CANLI SOHBET SİSTEMLERİ DERİN ONARIM, MANTIK HATALARI & KULLANICI KONFORU MASTER ŞARTNAMESİ

> **⚠️ YAPAY ZEKA GELİŞTİRİCİSİ İÇİN KESİN MÜHENDİSLİK TALİMATI (DERİN ANALİZ & SIFIR YÜZEYSELLİK):**
> Bu görev küçük bir yama değildir. Sistemler kâğıt üzerinde mevcut görünse de **canlı sohbet kullanımında kırık veya yanlış çalışmaktadır.**
>
> **⏱️ ÇALIŞMA VE DOĞRULAMA KURALI (TEST YAZMA / TEST KOŞMA YASAK):**
> - **Yeni birim testi YAZMA ve `./gradlew testDebugUnitTest` ÇALIŞTIRMA** — test koşumu çok uzun sürdüğü için vakti testlere harcamayacağız.
> - Bunun yerine tüm vaktini ve derinliğini doğrudan **üretim kodunu (production code) satır satır incelemeye, sessizce yutulan hataları bulmaya, mantık çakışmalarını çözmeye, edge-case'leri kapatmaya ve kullanıcı konforunu mükemmelleştirmeye** harca.
> - İşin sonunda yalnızca hızlı derleme kontrolü yap (`./gradlew compileDebugKotlin` veya `./gradlew assembleDebug`) ve sıfır derleme hatasıyla teslim et.
> - Kodu değiştirmeden önce ilgili tüm dosyaları (`EmochiRepository.kt`, `MemoryEngine.kt`, `MemoryRetrievalManager.kt`, `CastDetector.kt`, `CastMemberManager.kt`, `TimePerception.kt`, `StreamingTextSanitizer.kt`, `EmochiViewModel.kt`, `ChatScreen.kt`, `ChatScrollPolicy.kt`, `ChatMessageBubbles.kt`, `ChatInputDock.kt`, `ChatOverlays.kt`) **uçtan uca oku**, gerçek çalışma anı (runtime) akışını izle ve aşağıdaki 7 fazı eksiksiz uygula.
>
> **Kırmızı Çizgiler:**
> - `CancellationException` hiçbir `catch` bloğunda yutulmayacak.
> - `fallbackToDestructiveMigration` kesinlikle kullanılmayacak.
> - Mevcut Mor Cam görsel kimliği korunacak.

---

## FAZ 1 — `[[STATE_JSON]]` Sızıntısını %100 ve Kalıcı Olarak Yok Et (Sıfır Görünürlük)

### Sorun
Ana AI yanıtının sonuna eklenen `[[STATE_JSON]]...[[/STATE_JSON]]` (veya bozuk/eksik kapatılmış varyantları: `[[STATE_JSON`, ```` ```json {"emo":... ````, `STATE_JSON: {...}`) hem canlı SSE akışı sırasında ekranda anlık belirip sızıyor hem de bazı turlarda mesaj metnine veya `MessageVersionEntity.text` içine kaydolup sohbet balonunda kullanıcıya görünüyor.

### Kök Neden & Kesin 4 Katmanlı Savunma
1. **Katman 1 — Canlı SSE Akış Tamponu (`StreamingTextSanitizer.kt` & `EmochiRepository.kt`):**
   - Akış (streaming) sırasında ham tokenları doğrudan UI'a basma; son `24` karakterlik bir **lookahead (ileri bakış) tamponu** tut.
   - Metinde `[[STATE`, `[[/STATE`, `[STATE_JSON`, ```` ```json ```` (içinde `"emo"` / `"skip"` / `"cast_emo"` / `"scene_time"` geçen) veya satır başı `STATE_JSON` dizisi başladığı anda **akış görünür çıktısını o noktada kilitle (freeze)** — sonraki tüm karakterler yalnızca arka planda `rawFullResponse` tamponuna biriksin, UI'a tek bir köşeli parantez (`[`) bile sızmasın.
2. **Katman 2 — Merkezi & Dayanıklı Temizleyici (`EmochiRepository.cleanEmotionTags` + `ResponseSanitizer.kt`):**
   - Tek bir otoriter `stripAllInternalProtocolBlocks(raw: String): String` fonksiyonu yaz ve her yerde bunu kullan:
     - Standart blok: `\[\[STATE_JSON\]\][\s\S]*?(\[\[/STATE_JSON\]\]|$)`
     - Bozuk/eksik köşeli parantez: `\[{1,2}\s*STATE_JSON\s*\]{0,2}[\s\S]*$`
     - Markdown kod bloğu içine alınmış state JSON: ```` ```(?:json)?\s*\{[\s\S]*?"(?:emo|mood|skip|scene_time|cast_emo|trust|affection)"[\s\S]*?\}\s*``` ````
     - Çıplak sondaki JSON nesnesi: Metnin sonunda yeni satırdan sonra gelen ve içinde protokol anahtarları (`"emo"`, `"cast_emo"`, `"skip"`, `"scene_time"`, `"world_atmosphere"`) barındıran ham `{ ... }` bloğu.
   - Temizlik sonrası kalan gereksiz sondaki boş satırları (`trimEnd()`) temizle.
3. **Katman 3 — Veritabanı Yazım Kapısı (`EmochiRepository.kt` & `MessageVersionEntity`):**
   - `parseAndApplyEmotionUpdates` **ham (`rawFullResponse`)** metin üzerinden `STATE_JSON`'ı ayrıştırsın; ancak `MessageEntity.text` ve `MessageVersionEntity.text` içine **yalnızca `stripAllInternalProtocolBlocks(rawFullResponse)`** sonucu yazılsın.
4. **Katman 4 — UI Son Güvenlik Ağı (`ChatMessageBubbles.kt`):**
   - Eski veritabanından kalmış veya herhangi bir edge-case ile sızmış bir kayıt varsa bile, mesaj balonu metni ekrana basılmadan önce hafif bir `remember(msg.id, msg.text)` içinde `stripAllInternalProtocolBlocks(msg.text)` filtresinden geçsin. Kullanıcı ekranında hiçbir koşulda `STATE_JSON` veya ham JSON görünmeyecek.

---

## FAZ 2 — Neural Vault, Anı (Living Memory) ve Gizli RAG Sistemlerinin Gerçek Kullanım Onarımı

### Sorun
Kâğıt üzerinde çok katmanlı bellek mimarisi var ama canlı kullanımda:
- Neural Vault ya neredeyse hiçbir şey kaydetmiyor ya da alakasız/bozuk kayıtlar üretiyor;
- Anı (`Yaşanan Anılar`) sistemi ya hiç tetiklenmiyor ya da tamamen sessiz kalıyor;
- Ufak AI (`UTILITY`) JSON çıktısı ufak bir format sapmasında (`markdown fence`, tek tırnak, eksik virgül, farklı alan adı) sessizce çöküp tüm turu çöpe atıyor;
- Giriş kapıları (`shouldExtractMemoriesForTurn`) ve hız sınırlayıcılar (cooldown) yüzünden gerçek bilgi içeren turlar küratöre hiç ulaşmıyor.

### Yapılacaklar
1. **Sessiz Hata Avı & Dayanıklı JSON Ayrıştırıcı (`MemoryEngine.kt` & `EmochiRepository.kt`):**
   - Tur sonu küratörünün (`extractAndCommitTurnMemories`) neden çalışmadığını veya neden boş döndüğünü adım adım izleyen yapısal `Log.d("AsrodaMemory", ...)` teşhis logları ekle (kapı reddi, Ufak AI yanıtı, parse sonucu, Vault'a yazılan / Gizli RAG'a yazılan / Anı'ya yazılan sayıları).
   - Küratör JSON ayrıştırıcısını dayanıklı hâle getir:
     - Yanıt ```` ```json ... ``` ```` içinde veya önünde/arkasında açıklama metniyle gelse bile ilk `{` ile son `}` arasını güvenle ayıkla.
     - Hem `facts` hem `memories` hem `memory_facts` anahtarlarını, hem `living_memory` hem `memory_event` hem `ani` anahtarlarını tolere et.
     - `importance` değeri `"high"/"medium"/"low"` veya `1..10` string olarak gelirse sayıya çevir, tek bir alan bozuk diye tüm JSON paketini çöpe atma.
2. **Neural Vault (L1) vs. Gizli RAG (L2) Net & Güvenilir Ayrımı:**
   - **Giriş Kapısı (`shouldExtractMemoriesForTurn`):**
     - Sadece saf dolgu mesajlarını (`"tamam"`, `"hıhı"`, `"ok"`, `"devam"`, `"evet"`, `"hayır"`, `"selam"` gibi `< 10` karakterlik tek kelimeleri) atla.
     - Kullanıcı mesajı `>= 10` karakter olup herhangi bir olgu, isim, yer, ilişki, tercih, duygu, plan, söz veya hikâye gelişmesi içeriyorsa **VEYA** AI yanıtı `>= 100` karakterse küratör mutlaka çalışsın.
   - **Neural Vault'a (Kullanıcının Düzenleyip Silebildiği L1) Gidecekler:**
     - `isUserExplicit == true` VEYA `tier == CORE` VEYA `importance >= 6` olan tüm **kalıcı/önemli** bilgiler: kimlik (ad, soyad, yaş, meslek, şehir/ev), aile ve karakter ilişkileri, net tercihler/fobiler/alerjiler, verilen sözler/yeminler, sırlar, kalıcı yaralar, özel güçler, büyük görevler ve hikâye dönüm noktaları.
   - **Gizli Arka Plan RAG'a (L2) Gidecekler:**
     - `importance = 3..5` olan sahne detayları (o günkü kıyafet, yenen yemek, anlık mekân detayı, hava, yan ipuçları). Aynı `subject + key` gelirse eskiyi güncelle (upsert), Vault'u kirletme.
   - **Tekil vs. Çoklu Konu Koruması (Gerçeklerin Değiştirilmesini Bitir):**
     - `SINGLE_VALUE_BUCKETS` (`age`, `residence`, `location`, `marital_status`, `outfit_appearance`, `current_mood_state`) → yeni bilgi eskisini güncelleyebilir.
     - `MULTI_VALUE_BUCKETS` (`power_ability`, `mission_plan`, `relationship`, `health_injury`, `profession`, `secret`, `promise`, `allergy_phobia`, `favorite_*`) → **ASLA** sadece konu eşleşti diye eski gerçeği ezme; yalnızca açık çelişkide güncelle, aksi hâlde yanına ekle. `★` (`userCorrected`) kayıtlar asla otomatik ezilemez.
   - **Ufak AI Çevrimdışı / Hata Yedeği (Yerel Kural Tabanlı Çıkarım):**
     - Eğer Ufak AI timeout/hata verirse tur tamamen kaybolmasın: kullanıcının doğrudan kendisi hakkında verdiği açık kalıpları (`"adım ..."`, `"soyadım ..."`, `"yaşım ..."`, `"...'de yaşıyorum"`, `"alerjim var"`, `"sevmem"`, `"söz veriyorum"`) yakalayan hafif yerel fallback çıkarıcı devreye girip Neural Vault'a güvenle yazsın.
3. **Anı Sistemi (`Yaşanan Anılar / LivingMemoryPolicy`) Onarımı:**
   - Mevcut bozuk/aşırı kilitli eşikleri düzelt:
     - `MIN_SALIENCE = 7`, `LANDMARK_SALIENCE = 9`
     - `MIN_MESSAGE_GAP_STANDARD = 4` (2 tam tur)
     - `MIN_MESSAGE_GAP_LANDMARK = 2` (1 tam tur)
     - `MIN_REALTIME_COOLDOWN_MS = 30_000L` (30 saniye)
     - `MAX_NEW_MEMORIES_PER_STORY_DAY = 6` (`isLandmark` kotayı aşabilir)
   - `commitLivingMemory` içinde tarih/gün/cooldown hesaplarını denetle: yeni sohbetin ilk 4 mesajında `lastLivingMemoryMsgCount` başlangıç değeri yüzünden ilk büyük olayın (tanışma, kritik açılış olayı) bloke edilmesini engelle (`lastCount <= 0` ise gap kontrolünden muaf tut).
   - Küratör promptundaki baskıcı `"%80-85 null olmalıdır"` ifadesini kaldır; yerine net, dengeli kriter koy: sıradan selamlaşma/geçiş turlarında `null`, ama gerçek duygusal kırılma, itiraf, sır, yemin, kavga/barışma, ilk önemli tanışma, kritik karar veya unutulmaz sahnelerde **mutlaka** `salience 7..10` ile anı üret.
4. **Kısa Mesajlarda Amneziyi Bitir (`MemoryRetrievalManager.kt`):**
   - `"Devam et"`, `"Peki"`, `"Tamam"` gibi kısa mesajlarda `HYBRID_FAST` boş hafıza göndermesin: en güncel/kilitli **6 CORE/★ Neural Vault gerçeği + son 2 Yaşanan Anı + son 2 Gizli RAG sahne detayı + son 1 Checkpoint** her zaman enjekte edilsin.

---

## FAZ 3 — Oto Karakter Sisteminin Akıllı Önem Filtresi & Soyadı Güncellemesi (`CastDetector` + `CastMemberManager`)

### Sorun
Oto karakter sistemi sahnedeki önemli, hikâyeyi etkileyen karakterleri kaçırırken; tek cümlede geçen önemsiz arka plan figüranlarını (ör. `"garson"`, `"taksici"`, `"koruma"`, `"kasiyer"`, `"sekreter"`, mekân/marka adları, tek seferlik geçiştirilen isimler) kadroya ekliyor. Ayrıca önce tek adıyla (`"Ali"`) eklenen karakterin soyadı (`"Ali Yılmaz"`) sonradan ortaya çıkınca güncellenmiyor.

### Yapılacaklar
1. **Anlatısal Önem Puanlama Motoru (`CastSignificanceScorer` — `CastDetector.kt`):**
   - Bir adayın kadroya alınabilmesi için yalnızca büyük harfli özel isim olması yetmez; **Anlatısal Önem Puanı (`0..100`)** hesaplansın ve eşik (`>= 55`) geçilmeden otomatik eklenmesin:
     - **+35 puan:** Karakterin doğrudan konuşma satırı / diyaloğu var (`"..." dedi <Ad>`, `<Ad>: "..."`, `<Ad> gülerek "..."`).
     - **+30 puan:** Kullanıcı mesajında doğrudan hitap ediliyor veya kullanıcı tarafından tanıtılıyor (`"Benim kardeşim Kerem"`, `"Doktor Selin'i ara"`).
     - **+25 puan:** Açık ilişki/rol bağı tanımlanıyor (`abisi`, `kardeşi`, `komiser`, `sevgilisi`, `düşmanı`, `patronu`, `ortağı`, `doktoru`).
     - **+20 puan:** Birden fazla cümlede veya birden fazla turda tekrar geçiyor (tekrarlayan karakter).
     - **+20 puan:** Duygusal veya olay örgüsü etkisi yüksek fiillerle geçiyor (kurtardı, ihanet etti, tehdit etti, itiraf etti, saldırdı, yardım etti).
     - **-50 puan (Sert Eleme — Figüran / Arka Plan Filtresi):** Yalnızca meslek/rol adıyla geçen isimsiz figüranlar (`garson`, `taksici`, `şoför`, `koruma`, `bekçi`, `kasiyer`, `hemşire`, `polis`, `asker`, `müşteri`, `adam`, `kadın`, `çocuk`, `yaşlı adam`, `genç kız`) — yanında özel isim yoksa **ASLA** kadroya alınmaz!
     - **-40 puan:** Sadece geçmiş bir anıda/örnekte tek kez anılan ama sahnede aktif olmayan uzak isimler (ör. `"Tıpkı Einstein gibi"`, `"Messi'nin golü gibi"`, `"Annemin arkadaşı Ayşe teyze de öyle derdi"` — gerçek dünyadaki ünlüler veya sahneye dahil olmayan benzetmeler elenir).
2. **Aday Havuzu (Pending Mention Buffer):**
   - İlk turda puanı `35..54` arasında kalan (henüz önemli mi önemsiz mi netleşmemiş) bir özel isim hemen kadroya eklenmez; bot bazlı hafif `pendingCastMentions` havuzunda tutulur. 2. kez sahnede geçip etkileşime girdiği anda puanı eşiği aşar ve **anında kadroya terfi eder**. Böylece ne tek seferlik önemsiz isimler kadroyu kirletir ne de önemli karakterler kaçırılır!
3. **Kullanıcı Mesajı + Diyalog İçi Tanıtım Taraması:**
   - `CastMemberManager.detectAndRegisterCastMembers` içinde hem `userQuery` hem `aiReplyText` birlikte taransın.
   - `STRIP_DQ_REGEX` uygulanmadan **önce** kendini tanıtma ve soyad kalıplarını (`"Ben <Ad> <Soyad>"`, `"Adım <Ad> <Soyad>"`, `"<Ad>'ın soyadı <Soyad>"`) yakala.
4. **Ufak AI `"cast_updates"` Kanalı & 3 Tabloda Atomik Soyadı Yükseltme:**
   - Küratör / Micro-AI promptuna açıkça şu kuralı koy:
     - **YENİ KARAKTER (`cast_new`):** Yalnızca sahnede aktif rol oynayan, diyaloga giren veya hikâye/ilişki açısından gerçekten önemli özel isimli karakterleri ekle; isimsiz figüranları (`garson`, `koruma`, `taksici`) ve tek seferlik benzetmeleri **KESİNLİKLE EKLEME**.
     - **MEVCUT KARAKTER GÜNCELLEME (`cast_updates`):** Mevcut kadrodaki bir karakterin soyadı, lakabı, yaşı, mesleği veya ilişkisi yeni ortaya çıktıysa bunu `cast_updates` ile bildir.
   - `"Ali"` → `"Ali Yılmaz"` yükseldiğinde `cast_members` (eski `"Ali"` alias olarak saklanır), `character_emotions` ve `entity_relations` (Bilgi Grafiği) tablolarını tek işlemde senkronize et.

---

## FAZ 4 — Zaman Algısı Motorunu (`TimePerception.kt`) Sıfırdan Kusursuzlaştır

### Sorun
Mevcut zaman algısı sistemi canlı sohbette hikâye zamanını hiç anlayamıyor: sahne sabahtan akşama veya ertesi güne geçmesine rağmen saat/gün sabit kalıyor, günün vakti yanlış dönüyor, gerçek dünya saati ile hikâye içi saat birbirine karışıyor veya geçmişe atıf yapan cümlelerde (`"yıllar önce"`, `"dün gece"`) yanlış sıçramalar yapıyor.

### Yapılacaklar
1. **Net Hikâye Saati & Takvimi Modeli (`TimePerception.kt`):**
   - Her bot için tek otoriter hikâye zamanı durumu tut:
     - `storyDayCounter: Long` (Gün 1, Gün 2, ...)
     - `storyCalendarDate: String` (ör. `"14 Mart 2026, Cumartesi"` veya evren takvimi)
     - `sceneTime: String` — 6 net dilim + saat aralığı:
       1. `Sabah` (06:00–11:59)
       2. `Öğle` (12:00–14:59)
       3. `Öğleden Sonra` (15:00–17:59)
       4. `Akşam` (18:00–20:59)
       5. `Gece` (21:00–23:59)
       6. `Gece Yarısı` (00:00–05:59)
2. **Güçlü Türkçe Zaman Geçişi & Gün İlerlemesi Ayrıştırıcısı (`parseStoryTimeAdvance`):**
   - Hem `[[STATE_JSON]]` içindeki `skip` / `scene_time` alanlarını hem de **kullanıcı + AI anlatı metnini** birlikte değerlendir (öncelik: açık `STATE_JSON.skip` → yoksa anlatıdaki kesin zaman geçişi):
     - **Gün Atlama Kalıpları:** `"ertesi sabah"`, `"ertesi gün"`, `"bir sonraki gün"`, `"sabah uyandığında"`, `"sabah güneş doğduğunda"`, `"geceyi atlatıp sabah"`, `"iki gün sonra"` (`+2`), `"üç gün sonra"` (`+3`), `"N gün sonra"` (`+N`), `"bir hafta sonra"` (`+7`), `"iki hafta sonra"` (`+14`), `"bir ay sonra"` (`+30`).
     - **Aynı Gün İçi Vakit İlerlemesi:** `"birkaç saat sonra"`, `"saatler geçtikten sonra"`, `"öğle saatlerinde"`, `"akşam olduğunda"`, `"hava karardığında"`, `"güneş batarken"`, `"gece yarısı"`, `"gece çöktüğünde"`.
     - **Doğal Gün Devri Kuralı:** Mevcut vakit `Gece` veya `Gece Yarısı` iken yeni vakit `Sabah` olarak algılanırsa `storyDayCounter` otomatik **`+1`** artsın ve `storyCalendarDate` 1 gün ilerlesin!
     - **Saat Bazlı Doğal Akış:** Uzun kesintisiz sahnelerde (ör. her 6–8 tam turda hiç zaman atlaması belirtilmediyse) zamanın tamamen donmaması için çok hafif doğal ilerleme önerisi veya sahne akışına göre vakit kontrolü yap (ama kullanıcının kurduğu sahneyi aniden bozmadan).
3. **Kesin Flashback / Geçmiş Atıf Koruması (Sıfır Yanlış Sıçrama):**
   - Aşağıdaki geçmiş zaman / anı kalıplarının geçtiği cümlelerde zaman atlamasını **kesinlikle yok say**:
     - `"yıllar önce"`, `"aylar önce"`, `"haftalar önce"`, `"günler önce"`, `"geçen yıl"`, `"geçen yaz"`, `"geçen hafta"`, `"dün gece ... olmuştu"`, `"çocukken"`, `"eskiden"`, `"bir zamanlar"`, `"hatırlıyorum da"`, `"o gün ... demişti"`, `"rüyasında"`.
   - **Gelecek Plan Koruması:** `"yarın buluşalım"`, `"haftaya gideriz"`, `"akşam ararım"`, `"ertesi gün konuşuruz"` gibi **henüz gerçekleşmemiş gelecek plan/söz** cümleleri takvimi ileri sarmasın! Yalnızca **gerçekleşmiş sahne geçişleri** (anlatı/eylem kipi veya kullanıcı tarafından açık sahne atlaması: `*ertesi sabah olur*`, `*2 saat sonra*`) zamanı ilerletsin.
4. **Gerçek Dünya Saati vs. Hikâye Saati Ayrımı (`SystemPromptBuilder.kt`):**
   - Sistem promptuna çok net, çakışmasız tek bir `[ZAMAN & TAKVİM GERÇEĞİ]` bloğu koy:
     - `ŞU ANKİ HİKÂYE ZAMANI: Gün ${bot.storyDayCounter} | ${bot.storyCalendarDate} | Vakit: ${bot.sceneTime}`
     - Açık talimat: *"Sahneyi bu vakte ve güne göre yaz (ör. vakit Gece ise güneşten bahsetme). Sahne ileri sararsa `[[STATE_JSON]]` içinde `scene_time` ve gerekirse `skip` değerini mutlaka güncelle."*
   - Gerçek dünya telefon saati (`realWorldGap`) yalnızca uzun süre sonra uygulamaya dönüldüğünde opsiyonel bağlam ipucu olarak ayrı etikette verilsin; asla hikâye içi takvimi bozmasın.

---

## FAZ 5 — Yeniden Oluştur (`Regenerate`) & Sürüm Geçişi (`‹ 1 / 2 ›`) Mantık & Tasarım Hatalarını Gider

### Sorun
Yeni eklenen yeniden oluştur ve sürüm geçişi sisteminde canlı kullanımda mantık, durum senkronizasyonu ve arayüz hataları oluşuyor.

### Kapsamlı Denetim ve Düzeltmeler (`EmochiViewModel.kt`, `EmochiRepository.kt`, `ChatMessageBubbles.kt`)
1. **İlk Yanıtın (Version 0) Garantili Korunması:**
   - Yeniden oluştur butonuna ilk kez basıldığında, akış başlamadan **önce** mevcut `targetMsg` (temizlenmiş metni + o anki bot duygu/takvim/kadro snapshot'ı) `message_versions` tablosuna `versionIndex = 0` olarak atomik yazılmalı.
   - Eğer yeni üretim sırasında ağ hatası olur veya kullanıcı "Durdur"a basıp iptal ederse: boş/yarım bozuk sürüm aktif bırakılmasın; `versionIndex = 0` olan sağlam önceki yanıta temizce geri dönülsün ve kullanıcıya kibar hata bildirimi gösterilsin.
2. **Çift Tıklama, Akış Çakışması & `UtilityAiCoordinator` Yarış Koruması:**
   - `_isSending.value == true` veya `isSwitchingVersion == true` iken hem `Yeniden Oluştur` hem `‹` / `›` sürüm okları kesinlikle kilitli (disabled) olsun.
   - Yeniden oluşturma veya sürüm değiştirme başladığı anda `UtilityAiCoordinator.invalidateBot(botId)` çağrılarak önceki sürümün arka plan bellek/kadro işi iptal edilsin (hayalet yazım sıfır).
3. **Doğru `activeVersionIndex` & `versionCount` Senkronizasyonu:**
   - Yeni sürüm tamamlandığında `versionIndex = maxExistingIndex + 1`, `versionCount = allVersions.size`, `activeVersionIndex = newVersionIndex` tek bir DB transaction'ı içinde güncellensin.
   - Sürüm değiştirildiğinde (`switchMessageVersion(msgId, targetIndex)`):
     - Sadece `MessageEntity.text` değil, o sürümün `postBotEmotionJson`, `postWorldAtmosphereJson`, `postStoryDayCounter`, `postStoryCalendarDate`, `postSceneTime` ve `postCastSnapshotJson` değerleri de atomik geri yüklensin.
     - Eğer `targetMsg` artık son mesaj değilse (üstüne sohbet devam ettiyse) sürüm değiştirme doğrudan geçmişi bozmasın; kullanıcıya temiz bir onay sun: **"🌿 Bu Sürümden Yeni Dal Aç"** veya **"Yalnızca Önizle"**.
4. **Görsel & Konfor Düzeni (`ChatMessageBubbles.kt`):**
   - `‹ 1 / 2 ›` kapsülü yalnızca `versionCount > 1` olduğunda ve okunaklı, minimum `32.dp` dokunma alanıyla görünsün; yatay kaydırma (swipe) olmasın.
   - Sürüm değiştirildiğinde sohbet listesinin scroll konumu **zıplamasın**, kullanıcı baktığı mesajın üstünde sabit kalsın.

---

## FAZ 6 — Sohbet Ekranı Kullanıcı Konforu & Scroll Mantığı (`ChatScreen.kt`, `ChatScrollPolicy.kt`, `ChatInputDock.kt`, `ChatOverlays.kt`)

### Sorun 1: Mesaj Oluşunca En Alta Gitmesi (Kullanıcı Başından Okuyamıyor!)
- **Mevcut Hata:** AI uzun bir yanıt üretmeye başladığında veya yanıt bittiğinde `LazyColumn` sürekli en alta (`scrollToItem(lastIndex)` / en alt piksele) yapışıyor. Kullanıcı uzun yanıtı başından okumak için her seferinde el ile yukarı kaydırmak zorunda kalıyor.
- **Kesin Çözüm (`ChatScrollPolicy.kt` & `ChatScreen.kt`):**
  1. Kullanıcı yeni mesaj gönderdiğinde: kullanıcı mesajı + yeni başlayan AI mesajı listeye eklendiği anda `LazyColumn` **bir kez** öyle bir konuma kaydırılsın ki **yeni AI mesajının BAŞLANGICI (üst kenarı)** (veya hemen üstündeki kullanıcı mesajıyla birlikte) ekranın üst kısmında rahatça görünsün.
  2. **Akış (Streaming) Boyunca Otomatik En Alta Çekmeyi KAPAT:** AI yanıtı uzadıkça ve ekran boyunu aştıkça `LazyColumn` kullanıcıyı kesinlikle en alta sürüklemesin! Kullanıcı yanıtı en başından sakin sakin okumaya başlasın, isterse kendi aşağı kaydırsın.
  3. **Akış Bitince de En Alta Zıplatma:** Yanıt tamamlandığında (veya aksiyon çubuğu / sürüm çubuğu eklendiğinde) ekranı en alta atma; kullanıcının okuduğu konumu koru.
  4. **Akıllı Yüzen Aşağı Ok (`↓`) Butonu:** Kullanıcı en altta değilse sağ altta (input dock üstünde) zarif, kompakt bir Mor Cam `↓` butonu görünsün; yalnızca kullanıcı ona dokunursa en alta yumuşak kaydırsın.

### Sorun 2: "Mesajı Düzenle"ye Tıklayınca Ekran Konumunun Bozulması
- **Mevcut Hata:** Bir mesajda "Düzenle"ye tıklandığında satır içi düzenleme kutusu veya klavye açılınca `LazyColumn` konumu yanlış yere kayıyor, düzenlenen mesaj ya üst barın arkasında kalıyor ya da klavyenin altında gizleniyor.
- **Kesin Çözüm (`ChatScreen.kt` & `ChatOverlays.kt`):**
  - Düzenleme deneyimini kaya gibi sağlam yap:
    - **Odaklı Mor Cam Düzenleme Bottom Sheet / Modalı:** "Mesajı Düzenle"ye tıklandığında `imePadding()` destekli, otomatik odaklanan, çok satırlı ve kaydırılabilir şık bir Mor Cam düzenleme penceresi açılır; kullanıcı klavye üstünde metni rahatça düzenleyip **Kaydet** dediğinde pencere kapanır ve arka plandaki `LazyColumn` konumu **1 piksel bile kaymadan** kaldığı yerde kalır!
    - **Alternatif Satır İçi (Inline) Düzenleme Kullanılıyorsa:** `editingMessageId` set edildiği anda klavye açılışını (`WindowInsets.ime`) bekleyip `listState.animateScrollToItem(index = targetIndex, scrollOffset = -dpToPx(72.dp))` ile düzenlenen mesajı üst barın hemen altında, klavyenin kesinlikle üstünde sabitle ve düzenleme bitince scroll'u zıplatma.

### Sorun 3: Diğer Günlük Kullanıcı Konforu İyileştirmeleri
- **Akış Sırasında Titreme (Jitter) Önleme:** Canlı streaming balonunda her token geldiğinde tüm mesaj listesinin gereksiz recompose olmasını önle (yalnızca aktif streaming mesajı state'i izlesin).
- **Sohbete İlk Giriş Konumu:** Sohbet ilk açıldığında son mesajın **başı** (eğer son mesaj ekrandan kısaysa son birkaç mesaj doğal olarak en altta) düzgün hizalanmış şekilde açılsın; boşluk veya yarı kesik balon kalmasın.
- **Yeniden Oluşturma Sırasında Konum Koruması:** Kullanıcı son AI mesajını yeniden oluşturduğunda ekran en alta zıplamasın, o mesajın başlangıcında sabit kalsın.
- **Hızlı Aksiyon Geri Bildirimi:** Kopyala, Düzenle, Sil, Dallan, Sürüm Değiştir işlemlerinde anlık hafif dokunsal geri bildirim (`HapticFeedbackType`) ve net kısa bildirim (Snackbar/Toast) ver.

---

## FAZ 7 — Derin Kod Denetimi & Hızlı Derleme Doğrulaması (Testsiz Final Kontrol)

> **Not:** Birim testi yazma ve `./gradlew testDebugUnitTest` çalıştırma.

Teslim etmeden önce şu 5 adımı doğrudan üretim kodu üzerinde bizzat doğrula:
1. **Tam Akış İzleme (Manual Trace):** Kullanıcı mesajı gönderimi → SSE streaming → `[[STATE_JSON]]` temizliği → `parseAndApplyEmotionUpdates` + `TimePerception` → `UtilityAiCoordinator` → Neural Vault / Gizli RAG / Anı → `CastDetector` + `CastMemberManager` → `ChatScreen` scroll konumu zincirinde hiçbir sessiz `catch`, null hatası veya ters çalışan koşul (`!`) kalmadığını satır satır kontrol et.
2. **Sürüm & Düzenleme Kontrolü:** Yeniden oluşturma iptali/hatası, `version 0` koruması, sürüm geçişi ve mesaj düzenleme sonrasında `LazyColumn` konumunun zıplamadığını doğrula.
3. **Kırık Import / Eksik Referans Kontrolü:** Değiştirilen tüm metod imzalarının proje genelindeki tüm çağıranlarla uyumlu olduğundan emin ol.
4. **Hızlı Derleme Doğrulaması:** `./gradlew compileDebugKotlin` (veya `./gradlew assembleDebug`) çalıştır ve **0 hata** ile geçtiğini doğrula.
5. **Kısa Özet Rapor:** Değiştirilen dosyaları ve her fazda çözülen kök nedenleri madde madde raporla.