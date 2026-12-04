# ⏳ ASRODA (EMOCHI) — YAPAY ZEKA DESTEKLİ HİBRİT ZAMAN ALGISI SİSTEMİ ŞARTNAMESİ

> **🎯 AMAÇ:**
> `TimePerception.kt`, `EmochiRepository.kt` (veya `EmotionAndTimeCoordinator.kt`), `SystemPromptBuilder.kt` ve `UtilityAiCoordinator.kt` üzerindeki **Hikâye Zamanı ve Takvim** sistemini yalnızca katı regex kalıplarından kurtarıp **Yapay Zeka Destekli Hibrit (3 Katmanlı)** bir yapıya kavuşturmak.
>
> **⏱️ DOĞRULAMA KURALI:** Yeni birim testi yazma ve `./gradlew testDebugUnitTest` çalıştırma. Yalnızca üretim kodunu temiz şekilde uygula ve `./gradlew compileDebugKotlin` (veya `./gradlew assembleDebug`) ile **0 hata** derlendiğini doğrula.
>
> **Kırmızı Çizgiler:**
> - `CancellationException` hiçbir yerde yutulmayacak.
> - Mevcut `[[STATE_JSON]]` sözleşmesi, `UtilityAiCoordinator` bot bazlı `Mutex` + jenerasyon kilidi ve geri sarma (`rewind`) / sürüm geçişi senkronizasyonu bozulmayacak.

---

## 1. Hikâye Zamanı Veri Modeli & Tek Otoriter Gerçeklik

Her botun aktif hikâye zamanı 3 net bileşenden oluşur ve **gerçek dünya telefon saatinden kesinlikle ayrı** tutulur:
1. **`storyDayCounter: Long`** — Hikâyenin kaçıncı günü (`Gün 1`, `Gün 2`, ...).
2. **`storyCalendarDate: String`** — Evren/hikâye takvim tarihi (ör. `"14 Mart 2026, Cumartesi"`). Gün ilerlediğinde takvim ve haftanın günü otomatik doğru devreder.
3. **`sceneTime: String`** — 6 net gün dilimi:
   - `Sabah` (06:00–11:59)
   - `Öğle` (12:00–14:59)
   - `Öğleden Sonra` (15:00–17:59)
   - `Akşam` (18:00–20:59)
   - `Gece` (21:00–23:59)
   - `Gece Yarısı` (00:00–05:59)

---

## 2. 3 Katmanlı Hibrit Zaman Algısı Mimarisi

Zamanı yalnızca kaba kelime eşleştirmesiyle değil, bağlamı gerçekten anlayan **3 katmanlı öncelik zinciriyle** yönet:

### Katman 1 — Ana AI Doğrudan Bildirimi (`[[STATE_JSON]]`)
- Ana AI yanıt sonunda `[[STATE_JSON]]` içinde açıkça `scene_time` veya `skip` (ör. `skip_days`, `skip_hours`, `scene_time: "Akşam"`) verdiyse ve bu değer mantık/flashback doğrulamasından geçiyorsa doğrudan uygulanır.
- Ancak Ana AI çoğu turda zamanı güncellemeyi unutabileceği veya belirsiz bırakabileceği için sistem tek başına Ana AI'a bağımlı kalmaz.

### Katman 2 — Yardımcı Yapay Zeka (Ufak AI / `ExecutionMode.UTILITY`) Bağlamsal Zaman Analizi
- **Sıfır Ek API Maliyeti (Birleşik Çağrı):** Ayrı bir ağ isteği açmak yerine, tur sonunda zaten çalışan birleşik `UtilityAiCoordinator` JSON şemasına opsiyonel **`"time_update"`** nesnesi ekle:
  ```json
  "time_update": {
    "changed": true,
    "days_passed": 0,
    "new_scene_time": "Akşam",
    "reason": "Güneşin battığı ve sokak lambalarının yandığı anlatıldı",
    "is_flashback_or_plan": false
  }
  ```
- **Ufak AI'a Verilecek Bağlam:**
  - Mevcut hikâye zamanı: `Gün ${bot.storyDayCounter} | ${bot.storyCalendarDate} | Vakit: ${bot.sceneTime}`
  - Son kullanıcı mesajı + son AI yanıtı.
- **Ufak AI Prompt Kuralları (Nüans Anlama):**
  1. **Gerçek Sahne Geçişini Yakala:** Açıkça `"ertesi gün"` yazmasa bile *"güneş ufukta kaybolurken sokak lambaları yandı"*, *"kahvaltı masasını topladılar"*, *"gece boyunca süren fırtına dinip ilk ışıklar vurduğunda"* gibi doğal edebi ipuçlarından vaktin ve gerekiyorsa günün ilerlediğini anla.
  2. **Flashback / Anı Koruması:** `"Yıllar önce o gece..."`, `"Geçen yaz..."`, `"Çocukken..."`, `"Dün gece ne olmuştu hatırlıyor musun?"`, `"Rüyasında..."` gibi geçmişe atıf yapan ifadelerde `changed = false`, `is_flashback_or_plan = true` dön — takvimi **ASLA** ilerletme.
  3. **Gelecek Planı / Söz Koruması:** `"Yarın buluşalım"`, `"Haftaya gideriz"`, `"Akşam seni ararım"`, `"Ertesi sabah konuşuruz"` gibi henüz gerçekleşmemiş niyet ve planlarda `changed = false`, `is_flashback_or_plan = true` dön.
  4. **Aynı Sahne İstikrarı:** Sahne aynı mekânda ve aynı vakitte normal diyalogla sürüyorsa `changed = false` dön; gereksiz yere her mesajda vakti zıplatma.
  5. **Geriye Gitme Yasağı:** Zaman doğal olarak ileri akar (kullanıcı açıkça `*2 saat öncesine dön*` gibi meta komut vermedikçe vakti geriye sarma).
- **Uygulama Güvenliği (`UtilityAiCoordinator`):**
  - `time_update` yalnızca `capturedGen == currentGen` kontrolünden geçtikten sonra (rewind/regenerate yarış koruması) botun veritabanı kaydına ve son `TurnRollbackSnapshotEntity` / `MessageVersionEntity` anlık görüntüsüne işlenir.

### Katman 3 — Yerel Deterministik Motor (`TimePerception.kt` — Çevrimdışı / Hızlı Yedek & Koruma Kalkanı)
- Ufak AI çevrimdışıysa, devre kesicideyse veya zaman aşımına uğradıysa yerel `TimePerception.parseStoryTimeAdvance(...)` otomatik devreye girer:
  - **Açık Gün Atlama:** `"ertesi sabah"`, `"ertesi gün"`, `"bir sonraki gün"`, `"sabah uyandığında"` (`+1`), `"N gün sonra"` (`+N`), `"bir hafta sonra"` (`+7`), `"bir ay sonra"` (`+30`).
  - **Vakit İlerlemesi:** `"öğle saatlerinde"`, `"akşam olduğunda"`, `"hava karardığında"`, `"güneş batarken"`, `"gece yarısı"`, `"sabahın ilk ışıkları"`.
  - **Doğal Gün Devri:** Mevcut vakit `Gece` veya `Gece Yarısı` iken yeni vakit `Sabah` olarak tespit edilirse (ister AI'dan ister yerel motordan gelsin) `storyDayCounter` otomatik **`+1`** artar ve `storyCalendarDate` 1 gün ilerler.
  - **Güvenlik Kelepçesi (Sanity Clamp):** Hem AI hem yerel motor çıktıları için mantık süzgeci uygula:
    - Tek turda metinde açıkça `"yıl/ay/hafta"` geçmiyorsa `days_passed` asla `> 7` olamaz.
    - Negatif `days_passed` değerleri yok sayılır.
    - Yerel flashback/plan negatif filtresi açık bir geçmiş atfı yakalarsa AI'ın yanlış pozitif sıçramasını da frenler.

---

## 3. Uzun Sahnelerde Doğal Zaman Akışı (Donmayı Önleme)

- Aynı vakitte art arda **8 tam tur (16 mesaj)** boyunca hiçbir zaman geçişi olmadıysa (ve sahne açıkça zamanın durduğu bir an değilse), sistem bir sonraki Ufak AI analizine hafif bir ipucu ekler: *"Bu vakitte 8 turdur kesintisiz sohbet sürüyor; sahne akışına uygunsa vaktin bir sonraki dilime geçip geçmediğini değerlendir."*
- Böylece karakterler 40 mesaj boyunca hiç bitmeyen bir "Öğleden Sonra" içinde donup kalmaz, ama kullanıcının sahnesi de zorla bozulmaz.

---

## 4. Sistem Promptu Enjeksiyonu (`SystemPromptBuilder.kt`)

Ana AI'ın zamanla çelişen (ör. vakit `Gece` iken *"güneş yüzüne vurdu"* gibi) hatalar yapmaması için sistem promptunda tek, net ve çakışmasız bir blok bulunsun:

```text
[ZAMAN & TAKVİM GERÇEĞİ]
- Şu Anki Hikâye Zamanı: Gün {storyDayCounter} | {storyCalendarDate} | Vakit: {sceneTime}
- Kural: Sahne betimlemelerini (ışık, hava, mekân kalabalığı, uyku/yemek düzeni) bu vakte uygun yaz.
- Sahne içinde belirgin bir zaman geçişi yaşanırsa [[STATE_JSON]] içinde "scene_time" ve gerekirse "skip" bilgisini güncelle.
```

- **Gerçek Dünya Saati İzolasyonu:** Kullanıcının uygulamayı gerçek hayatta saatler/günler sonra açması (`realWorldGap`) hikâye takvimini (`storyDayCounter` / `sceneTime`) **asla değiştirmez**; yalnızca istenirse duygusal özlem/karşılama bağlamı olarak ayrı bir satırda tutulur.

---

## 5. Geri Sarma, Sürüm Geçişi ve Dallanma Senkronizasyonu

- `TurnRollbackSnapshotEntity`, `MessageVersionEntity` ve `forkConversationAtMessage` akışlarında `storyDayCounter`, `storyCalendarDate` ve `sceneTime` alanlarının tamamı eksiksiz kaydedilip geri yüklenir.
- Kullanıcı bir yanıtı geri sardığında veya `‹ 1 / 2 ›` ile önceki sürüme döndüğünde hikâye zamanı da tam o turun zamanına geri döner.

---

## 6. Final Kontrol (Testsiz Hızlı Doğrulama)

1. `TimePerception.kt`, `UtilityAiCoordinator.kt`, `EmochiRepository.kt` (veya `EmotionAndTimeCoordinator.kt`) ve `SystemPromptBuilder.kt` arasındaki veri akışını satır satır kontrol et.
2. `./gradlew compileDebugKotlin` (veya `./gradlew assembleDebug`) çalıştırıp **0 hata** ile derlendiğini doğrula.