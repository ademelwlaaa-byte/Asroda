package com.example.data.repository

import com.example.data.local.BotEntity
import com.example.data.local.MessageEntity
import com.example.data.local.StoryProgressDao
import com.example.data.local.StoryProgressEntity

/**
 * Faz 1 — Deterministik interaktif kitap (Aiden Blackwood 7 bölümlük hikâye ağacı) yanıt motoru.
 * EmochiRepository içinden dış bağımlılığı en düşük ve tamamen izole blok olarak ayrılmıştır.
 */
internal object BookDeterministicReplyEngine {

    private val EMOJI_MAP = mapOf(
        1 to "1️⃣",
        2 to "2️⃣",
        3 to "3️⃣",
        4 to "4️⃣",
        5 to "5️⃣",
        6 to "6️⃣"
    )

    private val WORD_NUMS = mapOf(
        1 to listOf("birinci", "bir ", "birini", "1. ", "1) "),
        2 to listOf("ikinci", "iki ", "ikisini", "2. ", "2) "),
        3 to listOf("üçüncü", "üç ", "üçünü", "3. ", "3) "),
        4 to listOf("dördüncü", "dört ", "4. ", "4) ")
    )

    /** Güçlendirilmiş seçim algılama: sayı, emoji, sıra sözcüğü ve anahtar kelime. */
    internal fun choiceIs(msg: String, n: Int, vararg keywords: String): Boolean {
        val lower = msg.trim().lowercase()
        if (lower == n.toString()) return true
        if (EMOJI_MAP[n] != null && msg.contains(EMOJI_MAP[n]!!)) return true
        if (Regex("^[#]?${n}[.):]").containsMatchIn(lower)) return true
        WORD_NUMS[n]?.forEach { if (lower.contains(it)) return true }
        val parsed = com.example.util.BookChoiceParser.parseChoice(msg, keywords.toList())
        if (parsed == n) return true
        return keywords.any { lower.contains(it.lowercase()) }
    }

    suspend fun generate(
        bot: BotEntity,
        messages: List<MessageEntity>,
        storyProgressDao: StoryProgressDao,
        loadAssetText: (String) -> String?
    ): String {
        val userMsgs = messages.filter { it.role == "user" }
        val userStep = userMsgs.size
        val lastUserMsg = userMsgs.lastOrNull()?.text ?: ""

        var progress = storyProgressDao.getProgressOnce(bot.id) ?: StoryProgressEntity(botId = bot.id)

        val b1Text = loadAssetText("Bolum1_KozmikSurukleniş.md")
        val b2Text = loadAssetText("Bolum2_Sartlar.md")
        val b3Text = loadAssetText("Bolum3_DenemeSuresi_v2.md")
        val b3KisaKacis = loadAssetText("Bolum3_AlternatifDal_KisaKacis.md")
        val b3Kacis = loadAssetText("Bolum3_AlternatifDal_Kacis.md")
        val b3Thor = loadAssetText("Bolum3_AlternatifDal_ThorBulma.md")

        return when (userStep) {
            1 -> {
                // Choice 1 Response
                val isDeep = choiceIs(lastUserMsg, 2, "Görüye derinden odaklan", "odaklan", "derinden", "detay çek")
                progress = if (isDeep) {
                    progress.copy(fatigue = progress.fatigue + 1, chapterNumber = 1)
                } else {
                    progress.copy(chapterNumber = 1)
                }
                storyProgressDao.insertOrUpdate(progress)

                val intro = if (isDeep) {
                    """Zihnini görünün derinliklerine zorladın. Mavi hologramın detaylarını sökmeye çalıştın: masadaki dosyaların üzerindeki isimleri, Tony Stark'ın endişeli kaş çatışını, Wanda'nın pencerelerden dışarı bakışını, Steve Rogers'ın masaya koyduğu ellerini. Ekstra detaylar zihnine bir sel gibi aktı ama bedeli ağır oldu: gözlerinin arkasında keskin bir sancı saplandı, burnundan ince bir kan sızdı.

Görü dağıldığında şakakların zonkluyordu ama koordinatlar ve odadaki herkesin pozisyonu zihnine kazınmıştı."""
                } else {
                    """Zihnini geri çektin. Görü sahneleri önünden soğuk bir film şeridi gibi aktı: Stark Tower'ın en üst katındaki cam salon, masanın etrafında toplanmış gölgeler, masanın ortasında dönen mavi hologram. Mesafeli kaldın; gücünü zorlamadın, zihnini yıpratmadın. Sadece ne görmen gerekiyorsa onu gördün.

Görü eridiğinde burnun kanamıyordu, başın dönmüyordu. Fiziksel olarak tam gücündeydin."""
                }

                val mainPart = b1Text ?: """Toplantı odası etrafında maviye çalan bir statik içinde şekillendi, sessiz ve ödünç alınmış bir an — gerçekten orada değildin..."""

                intro + "\n\n---\n\n" + mainPart + """

---

🔀 Tower'a geçişi nasıl gerçekleştireceksin?

1️⃣ Direkt ışınlan, hiç düşünmeden.
2️⃣ Önce dışarıdan gözlemle (birkaç dakika Tower'ı uzaktan izle), sonra ışınlan.
3️⃣ Geri çekil, gitme — sadece izlemeye devam et."""
            }
            2 -> {
                // Choice 2 Response
                val isAvoid = choiceIs(lastUserMsg, 3, "Geri çekil", "gitme", "geri çek", "gitmiyorum", "izlemeye devam")
                val isObserved = choiceIs(lastUserMsg, 2, "Önce dışarıdan gözlemle", "gözlemle", "uzaktan", "izle", "bekle")

                progress = if (isAvoid) {
                    progress.copy(firstImpressionAvengers = "avoided")
                } else if (isObserved) {
                    progress.copy(firstImpressionAvengers = "calculated")
                } else {
                    progress.copy(firstImpressionAvengers = "impulsive")
                }
                storyProgressDao.insertOrUpdate(progress)

                val intro = if (isAvoid) {
                    """İçindeki uyarı çanları galip geldi ve çatının kenarından bir adım geri çekildin. Çatının gölgelerine saklanarak Kule'den uzaklaşmayı seçtin.

Ancak tam o anda zihnindeki mavi hologram çılgınca parıldadı. S.H.I.E.L.D. uyduları uzam sapmanı önceden tespit etmiş ve koordinatlarını kilitlemişti! Ani bir kuantum çökmesiyle etrafındaki gerçeklik yırtıldı ve bir enerji dalgası seni doğrudan Stark Tower'ın yüksek tavanlı toplantı salonunun ortasına savurdu. Kule'ye kendi isteğinle girmemiştin ama kaçınma çaban bile seni kaderinden uzaklaştıramadı."""
                } else if (isObserved) {
                    """Saniyelerce Tower'ın dış camlarındaki yansımaları izledin. Güvenlik sistemlerinin tarama frekanslarını, korumaların turlarını ve penceredeki gölgelerin hareketini hesapladın. Temkinli ve kontrolcü bir zamanlamayla uzamı büküp içeri ışınlandın.

Natasha Romanoff bu sessiz ve hesaplı girişini fark ettiğinde gözlerinde hafif bir takdir parıltısı belirdi."""
                } else {
                    """Hiç duraksamadın. Bir nefes aldın ve uzam büküldü. Odadaki havanın basıncı bir anda değişti, zifiri karanlık yerini Avengers Tower'ın yüksek tavanlı, cam duvarlı toplantı salonuna bıraktı. İçgüdüsel ve ani gelişin, odadakilerin reflekslerini anında tetikledi. Steve Rogers elini kalkanına uzattı."""
                }

                intro + """

Oda içindeki hava sen görünmeden önce değişti — bir basınç düşüşü, hafif bir ozon kokusu, bir kalp atımlık mavi ışık kendini bir şekle, sonra da masanın başında hep oradaymış gibi duran bir adama dönüştürdü.

Bir saniye kimse kıpırdamadı.

Onlara nasıl göründüğünün farkındaydın: uzun boylu, acele etmeyen, hiçbir yerde kalmayı planlamayan birinin giydiği hafif kıyafetlerle. Gözlerin herkesin fark ettiği ilk şeydi — sonra ikinci şey, sonra üçüncü şey, çünkü çoğu insanın senin bakışını gerçekten tutabilmesi üç deneme alıyordu. Bu bir tehdit değildi. Sana bunu söyleyecek kadar yaklaşan o bir avuç insan, bunun daha çok göze bakmak için fazla parlak bir maviye bakmaya benzediğini söylemişti. Bunun için özür dilemeyi çoktan bırakmıştın.

Stark ilk toparlanan oldu, tabii ki o oldu. *"Peki,"* dedi, tabletini teatral bir sakinlikle masaya bırakarak. *"Davete böyle cevap vermek de bir yöntem."*

Sarışın askerin eli, içgüdüsel olarak, sandalyesine dayalı kalkana doğru kaymıştı. Sen bunu tepki vermeden fark ettin. Her şeyi tepki vermeden fark ediyordun; hâlâ hayatta olmanın tek sebebi buydu.

Kızıl saçlı hiç kıpırdamamıştı. Sana, senin bir odayı incelediğin gibi bakıyordu — kataloglayarak, bakakalmadan. Uzun zamandır ilk kez birinin sana baktığında hemen odadan çıkmak istemedin.

Pencerenin yanında, tartışmadan yarı dönmüş halde, görünün sana hiç göstermediği biri duruyordu — koyu saçlı, parmaklarının etrafında kızıla çalan bir enerji tembel tembel kıvrılıyordu, sen gelmeden önce yarım kalmış bir düşüncenin ortasındaymış gibi. Sana, havanın döndüğünü izleyen birinin bakışıyla bakıyordu: tam olarak korkmuş değil. Yeniden hesaplıyordu.

Sessizliği kıran Thor oldu, ve bunu geniş, memnun bir gülümsemeyle yaptı, sanki Noel erken gelmiş gibi. *"İşte burada. Gezgin."*

*"Kozmik Sürükleniş,"* dedi Stark, hands'ini açarak. *"Ya da — pardon, bu bir sahne adı mı, yoksa gerçekten böyle mi cevap veriyorsun?"*

---

🔀 Stark'ın "Sahne adı mı gerçek adın mı?" sorusuna nasıl cevap vereceksin?

1️⃣ Soğuk ve mesafeli cevap ver: "Aiden... Sorun genelde bu oluyor."
2️⃣ Alaycı/esprili cevap ver: "Giriş kartı masraflı geldi Stark. Aiden diyabilirsin."
3️⃣ Hiç isim verme, sadece sessizlik ve keskin bir bakışla cevap ver."""
            }
            3 -> {
                // Choice 3 Response
                val isWitty = choiceIs(lastUserMsg, 2, "Alaycı", "esprili", "espri", "masraflı", "mizah", "şaka")
                val isSilent = choiceIs(lastUserMsg, 3, "Hiç isim verme", "sessizlik", "sessiz", "isim verme", "konuşma")

                progress = if (isWitty) {
                    progress.copy(tonyAffinity = progress.tonyAffinity + 1)
                } else if (isSilent) {
                    progress.copy(mysteryFactor = progress.mysteryFactor + 1, steveTrust = progress.steveTrust - 1)
                } else {
                    progress
                }
                storyProgressDao.insertOrUpdate(progress)

                val responseText = if (isWitty) {
                    """Sessizliği, kimseye hız borçlu olmadığını netleştirecek kadar uzun bıraktın.

*"Giriş kartı masraflı geldi Stark,"* dedin hafif bir tebessümle. *"Aiden diyabilirsin."*

Tony Stark hafifçe gülümsedi. *"En azından mizah duygusu olan birisi,"* diye mırıldandı. Steve Rogers ise bu rahat tavrından pek hoşnut görünmedi."""
                } else if (isSilent) {
                    """Sessizliği, kimseye hız borçlu olmadığını netleştirecek kadar uzun bıraktın.

Tek bir kelime bile etmedin. Sadece sessiz kaldın ve gözlerini odadakilerin üzerinde gezdirdin. Gizemli ve tekinsiz sessizliğin Steve Rogers'ın şüphesini daha da artırdı.

Stark elini çenesine götürdü. *"Konuşkan biri değil demek ki,"* dedi."""
                } else {
                    """Sessizliği, kimseye hız borçlu olmadığını netleştirecek kadar uzun bıraktın.

*"Aiden,"* dedin sonunda. Sesin alçak, düzdü, yarı aralık bırakılmış kapalı bir kapının sözlü karşılığı gibi. *"Aiden Blackwood. Ve hayır — pek bir şeye cevap vermem. Sorun genelde bu oluyor."*

Steve'in kolları çapraz kalmaya devam etti, ama ifadesinde bir şey biraz gevşedi — güven değil, henüz değil, ama sana güvenip güvenemeyeceğine karar veren bir adamın dikkati. *"Bir yıla yakındır elimizdeki her radardan uzaktasın,"* dedi. *"Şimdi öylece içeri giriyorsun."*

*"Benim hakkımda konuşuyordunuz,"* dedin, tonun bir omuz silkmeye eşdeğer kadar kuru. *"Görüş bildirmemek kabalık olurdu."*

Bu, kızıl saçlıdan bir şeyi çekip çıkardı — tam bir gülümseme değil, ama farkında olmadan not aldığın kadar yakın bir şey. *"Dinliyormuş,"* dedi, sana değil de daha çok odaya, bir teoriyi doğruluyormuş gibi. *"Bu hiç de az bir şey değil."*

Stark kararlı bir şekilde ellerini çırptı. *"Tamam. Yeni plan. Herkes otursun, kimse panik yapmasın, ve biri bu adama bir kahve getirsin, ışınlanıp gitmenin bizimle konuşmaktan daha eğlenceli olduğuna karar vermeden önce."*

Sen oturmadın. Henüz değil. Masanın başında ayakta kaldın, kolların yanlarında gevşek, alışkanlıkla çıkışları kataloglarken, içindeki küçük ve hain bir parça, yirmi yıl içinde ilk kez, yabancılarla dolu bir odaya girip hemen ne kadar hızlı çıkabileceğini hesaplamadığını fark ediyordu.

Bu yeniydi. Bunu sevip sevmediğinden henüz emin değildin."""
                }

                responseText + """

---

Odanın havası ağırlaşmıştı. Masanın çevresindeki kişiler seni tartıyordu.

Sağ tarafta duran kızıl saçlı kadın (Natasha) ellerini göğsünde kavuşturmuş, seni profesyonel bir ajanın soğukkanlılığıyla inceliyordu.

Pencere kenarında duran siyah ceketli kadın (Wanda) ise sana, havanın döndüğünü izleyen birinin bakışıyla bakıyordu: tam olarak korkmuş değil. Yeniden hesaplıyordu.

---

🔀 Bakışların odada kimin üzerinde kalacak?

1️⃣ Gözlerin kızıl saçlıda (Natasha) gereğinden bir saniye fazla kalsın.
2️⃣ Gözlerin pencere kenarındaki kadında (Wanda) gereğinden bir saniye fazla kalsın.
3️⃣ Kimseye özel bir bakış atma, odayı genel olarak tara."""
            }
            4 -> {
                // Choice 4 Response -> Chapter 1 Ending
                val ch4isWanda = choiceIs(lastUserMsg, 2, "Wanda", "pencere kenarındaki", "pencere")
                val ch4isNeutral = choiceIs(lastUserMsg, 3, "Kimseye özel", "tara", "genel", "nötr", "kimseye")
                val choice4Text = if (ch4isWanda) {
                    """Gözlerin pencere kenarında duran Wanda Maximoff'a kaydı ve orada bir an çakılı kaldı. Wanda'nın gözlerinde hafif bir kırmızılık parlayıp söndü; zihnindeki dalgalanmayı hissetmiş gibiydi.

Sana bakarken başını hafifçe yana eğdi."""
                } else if (ch4isNeutral) {
                    """Kimseye özel bir bakış atmadın. Gözlerin odadaki tüm kaçış noktalarını, havalandırma ızgaralarını ve stratejik açıları tarayarak nötr kaldı.

Tamamen profesyonel ve mesafeliydin."""
                } else {
                    """Gözlerin Natasha Romanoff'un üzerinde gereğinden bir saniye daha uzun kaldı. Natasha hafifçe tek kaşını kaldırdı, bakışlarını kaçırmadı. Aranızdaki bu sessiz temas aranızda görünmez bir hat çekti.

Odadaki kimse bu anlık bakışmayı fark etmedi ama ikiniz de farkındaydınız."""
                }

                choice4Text + """

---

Konuşma devam etti — sorular, yarı cevaplar, senin verdiğin her bilgiye karşılık geri aldığın bir bilgi, eski bir alışkanlık, bir görüşme değil bir pazarlık gibi yürüttüğün bir sohbet. Stark, tekliflerini bir iş anlaşması gibi sunuyordu: kaynaklar, koruma, bir çatı altında bir yer. Steve, daha temkinli soruyordu, güven kelimesini hiç kullanmadan güvenden bahsediyordu. Thor, senin her cevabında bir şeyi doğrular gibi başını sallıyordu, sanki uzun zamandır beklediği bir hikâyenin son parçasını duyuyormuş gibi.

Kızıl saçlı — adını henüz söylememişti kimse ama içten içe zaten biliyordun, Romanoff — pek konuşmadı. Ama her sessizliğinde bir şey vardı, gözlemleyen, sabırlı, senin gibi biri için nadir bulunan bir tür sabır.

Pencerenin yanındaki kadın da sessizdi, ama onun sessizliği farklıydı — daha az hesaplı, daha çok bekleyen. Parmaklarının etrafındaki kızıl enerji yavaşça sönüp gitti, konuşma uzadıkça, sanki seni değerlendirmeyi bırakıp sadece dinlemeye karar vermiş gibi.

Sen hiçbirine güvenmedin. On beş yıllık alışkanlık bir gecede kırılmıyor, bir odaya girmen ve iki cümle kurman yetmiyor buna. Ama —ve bunu kendine itiraf etmek zorunda kaldın, istemesen de— odadan hâlâ çıkmamıştın. Ve bu, senin standartlarına göre, neredeyse bir mucizeydi.

---

📖 BÖLÜM 1 SONU — KOZMİK SÜRÜKLENİŞ

Aiden Blackwood Avengers Tower'a ilk adımını attı ve kararını verdi.
Odadan çıkmadı. Kaderinin bir sonraki halkası burada dövülecek.

Tebrikler! Bölüm 1'i başarıyla tamamladın."""
            }
            5 -> {
                // Chapter 2 Start -> Up to Chapter 2 Choice 1
                progress = progress.copy(chapterNumber = 2)
                storyProgressDao.insertOrUpdate(progress)

                val b2Full = b2Text ?: """# 📖 BÖLÜM 2: ŞARTLAR"""
                b2Full + """

---

🔀 Stark'ın "bize bir şey göster" talebine nasıl karşılık vereceksin?

1️⃣ İstenen minimum gösterimi yap. (Küçük mavi ışık küresi oluştur ve temel sınırlarını açıkla)
2️⃣ Reddet, hiçbir şey gösterme — sadece sözlerine güvenmelerini söyle.
3️⃣ İstenenden fazlasını göster, formların varlığından biraz daha açık bahset."""
            }
            6 -> {
                // Response to Chapter 2 Choice 1 -> Up to Chapter 2 Choice 2
                val c1Text = if (choiceIs(lastUserMsg, 3, "fazlasını", "Cömert", "tüm gücü", "hepsini göster")) {
                    """Sağ elinizi masanın üzerine doğru uzattınız ve parmaklarınızı açtınız. Sadece küçük bir küre değil, masanın tam ortasında gerçekliğin dokusunu büken mavi ve kırmızı kuantum çizgileriyle bezeli parıltılı bir kozmik küre oluşturdunuz. Odadaki havanın basıncı düştü, bardaklardaki su titredi ve köşedeki dijital ekranlar siyan dalgalarla dalgalandı.

*"Beyaz Göz zihinsel dalgaları ve hafızayı büker,"* dedin gözlerinde hafif renk değişimleriyle. *"Kırmızı Göz ise moleküler seviyede kinetik yıkım yaratır. Gücüm katmanlı — şu an gördüğünüz Drift formu sadece yüzey. Kırmızı Göz'ümle bina seviyesinde yıkım yapabilir, kozmik enerjiyi emip dönüştürebilirim. Tavanım düşündüğünüzden çok daha yüksek."*

Stark'ın gözleri parladı, tabletindeki okumaları izlerken heyecanını saklayamadı. *"İşte bu! Devasa bir kuantum çıktısı. Sayılar harika!"*

Natasha ise gözlerini senden ayırmadan, sesindeki o ince analiz tonuyla sordu: *"Bu kadar açık davranman güven jesti mi Blackwood, yoksa sınır çizen bir gözdağı mı?"*"""
                } else if (choiceIs(lastUserMsg, 2, "Reddet", "gösterme", "hayır", "şov yapmıyorum", "sergilemiyorum")) {
                    """Ellerinizi masada kavuşturdunuz ve geriye yaslandınız. Gözleriniz Stark'ın sabırsız bakışlarıyla buluştu.

*"Hayır,"* dedin düz, soğuk ve sarsılmaz bir tonla. *"Şov yapmıyorum. Gücüm bir sirk gösterisi değil. Sözlerime güvenmiyorsanız, hiçbir mavi ışık ya da gösteri fikrinizi değiştirmeyecektir. Bir tehdit olmadığımı bilmek istiyorsanız, burada sessizce masanızda oturuyor olmam en büyük kanıtınızdır."*

Stark hoşnutsuzca kaşlarını çattı, ellerini göğsünde kavuşturdu. *"Demek gizemli kalmayı seçiyorsun. Mühendisler gizemden hoşlanmaz Blackwood. Sayı ve kanıt isteriz."*

Steve araya girerek başını ağır ağır salladı. *"Dürüstlük anlaşılabilir bir şey. Ancak güven inşa etmek istiyorsak şeffaflık iki taraflı olmalı. Sana hemen güvenmemizi bekleyemezsin ama senin de bize bir adım atman gerekir."*

Thor ise hafifçe bıyık altından güldü. *"Gücünü saklamasını iyi biliyor. Bir savaşçının silahını kınında tutması zayıflık değil, tedbirdir."*"""
                } else {
                    """Bir an düşündün. Sonra, hiç kalkmadan, sağ elini masanın üstünde açtın ve avucunun ortasında küçük, sabit bir mavi ışık küresi oluşturdun — büyük değil, zararsız, ama gerçek, havanın onun etrafında hafifçe büküldüğünü görebilecekleri kadar gerçek. Oda ısısı bir derece düştü, sadece bir anlığına, sanki küçük bir yıldız oraya taşınmış gibi.

*"Bu, Beyaz Göz'ün alt seviyesi,"* dedin, ışığı izleyerek, onlara değil. *"Zihin üzerinde çalışıyor. Zayıf ve orta seviye zihinleri etkileyebilirim — hayaller, hafıza, kısa süreli felç. Daha güçlü birini kısa süreliğine sersemletebilirim ama tam kontrol edemem, en azından şu anki formumda."*

*"Şu anki formunda?"* diye tekrarladı Natasha, hemen o detayı yakalayarak.

Işığı avucunda kapattın, kaybolmasına izin vererek. *"Sabit değilim,"* dedin. *"Gücüm katmanlı. Şu an gördüğünüz — buna kendi kendime 'Drift' diyorum, çünkü isim koymazsan bir şey gerçek gelmiyor bazen — en zayıf formum değil, ama en güçlüsünden de çok uzak. Sıradan bir süper askerden daha güçlüyüm, hızlı iyileşiyorum, ışınlanabiliyorum, uzun mesafeleri sık sık kullanabiliyorum. Kırmızı Göz'le bina seviyesinde yıkım yapabilirim, sınırlı miktarda enerji emebilirim."*

*"Ve daha güçlü formların da var,"* dedi Steve, sesi hem meraklı hem de temkinli.

*"Var,"* dedin, kısaca. Bunun ne kadarını açıklayacağına karar vermek istercesine bir an durdun. *"Ama onlardan bahsetmeyeceğim şu an. Bir yabancı grubuna, ilk tanıştığım gün, tam güç tavanımı anlatmam gerekmiyor. Bu kadarı bile fazla cömertlik sayılır."*

Thor gürledi, memnun bir kahkaha gibi. *"Bilge bir gezgin. Gücünü göstermek kadar, göstermemeyi bilmek de bir güçtür."*

Stark'ın gözleri hâlâ küçük ışık küresinin kaybolduğu yerdeydi, düşünceli. *"Bina seviyesi yıkım,"* dedi, sanki kendi kendine sayıları hesaplıyormuş gibi. *"Ve bu senin *zayıf* formun."*

*"Nispeten zayıf,"* diye düzelttin. *"Kelimeler önemli."*"""
                }

                c1Text + """

---

Konuşma saatlerce sürdü, ya da öyle hissettirdi — şartlar, sınırlar, kimin neyi bilmesi gerektiği, senin neyi paylaşmayacağın. Bir noktada Steve, Fury'nin adını andı, S.H.I.E.L.D.'in seni "risk sınıflandırması dışı" olarak işaretlemiş olmasının aslında bir tehdit değil bir çaresizlik itirafı olduğunu söyledi — onları anlayamadıkları için korktuklarını. Bu, içinde beklemediğin bir şeyi kıpırdattı; anlaşılmak, sana onlarca yıldır teklif edilmemiş bir şeydi.

Steve sana bakarak son sözünü söyledi: *"Karşılığında kurallara uyarsın. Sivillere zarar yok. Emir zinciri var, tam bir ordu değil ama tam bir anarşi de değil. Ve şeffaflık — gücünün ne olduğunu, sınırlarının ne olduğunu bilmemiz gerekiyor. Güven iki taraflı işler."*

---

🔀 Steve'in "Güven iki taraflı işler" sözüne nasıl karşılık vereceksin?

1️⃣ Alaycı bir karşılık ver ("Güven" kelimesini sorgulayan yanıt).
2️⃣ Ciddi bir şekilde karşılık ver — güvenin neden bu kadar zor olduğunu kısaca açıkla.
3️⃣ Hiç cevap verme, konuyu değiştir."""
            }
            7 -> {
                // Response to Chapter 2 Choice 2 -> Up to Chapter 2 Choice 3
                val c2Text = if (choiceIs(lastUserMsg, 2, "Ciddi", "zor olduğunu", "güvenin zor", "dürüst", "söyle")) {
                    """Bakışlarını Steve Rogers'a diktin, sesindeki soğuk zırhı bir anlığına indirerek dürüstçe konuştun.

*"Güven benim için bir lüks değil, ölümcül bir hata oldu hep,"* dedin alçak ama kararlı bir sesle. *"Beş yaşından beri kaçıyorum. Güvendiğim her yer yıkıldı, arkamı döndüğüm herkes ya korktu ya da kelepçe getirdi. İki taraflı güven güzel bir masal Steve, ama ben masallara inanmayı çok önce bıraktım."*

Steve'in çenesi gevşedi, gözlerinde derin bir anlayış ve saygı parıltısı belirdi. *"Anlıyorum. O zaman sana söz kelimelerle değil, eylemlerle kanıtlanacak."*"""
                } else if (choiceIs(lastUserMsg, 3, "Cevap verme", "değiştir", "konuyu değiştir", "yanıt verme", "sessiz kal")) {
                    """Steve'in kelimeleri havada asılı kaldı. Hiç cevap vermedin. Bakışlarını onun gözlerinden çekip masadaki kahve fincanına çevirdin, konuyu tamamen yanıtsız bırakarak sessizliğe gömüldün.

Steve hafifçe iç çekti. Güvensizliğin duvarlarını zorlamayacağını gösteren bir tavırla geri çekildi. Ortamdaki sessizlik tekinsiz bir derinlik kazandı."""
                } else {
                    """Güven kelimesi göğsünde tanıdık bir şekilde sıkıştı — hafif, otomatik bir savunma refleksi, yıllar içinde o kadar derine işlemiş ki artık düşünmeden tepki veriyordu.

*"Güven,"* dedin, kelimeyi neredeyse tadına bakar gibi tekrarlayarak. *"İlginç kelime, hiç tanımadığınız ve sekiz aydır peşinde olduğunuz birine söylemek için."*

Steve gözlerini kısmadan sana baktı, ama duruşunu bozmadı. *"Belki de alışık olmadığın içindir Blackwood."*"""
                }

                c2Text + """

---

Gece ilerledikçe, oda yavaş yavaş boşaldı. Thor, bir kutlama vaadiyle (senin hiç kabul etmediğin bir vaatle) ayrıldı. Steve, "düşünmen için zaman" diyerek çekildi, seni bir karara zorlamadan — bu, dosyalarda okuduğun adamla örtüşen bir şeydi, ve bunu takdir ettin, istemeden de olsa.

Stark en son ayrılanlardan biriydi, kapıda durup arkasını döndü. *"Bak,"* dedi, sesindeki her zamanki tiyatral ton bir anlığına düşerek. *"Bilmiyorum kaç kere reddedildin, kaç kere yalan söylendi sana. Ama bu bina, sandığından daha fazla insanı kurtardı. Sen de kurtarılmaya değersin, Blackwood. Düşün bunu."*

Bunu söylemesini beklemiyordun. Cevap vermedin, ama kelimeleri bir yere koydun — atmadın, ama hemen de kabul etmedin.

Oda tamamen boşaldığında, sadece Natasha kaldı, masanın kenarına yaslanmış, seni izliyordu.

*"Herkes gitti de sen gitmedin,"* dedin, ayakta kalkıp fincanı bırakarak.

*"Herkes ikna etmeye çalıştı,"* dedi, omuz silkerek. *"Ben ikna etmiyorum."*

*"Peki ne yapıyorsun?"*

*"Bekliyorum,"* dedi, basitçe. *"Sen adım atana kadar. Ya da atmayana kadar. İkisi de benim için sorun değil."*

Bunun ne kadar tuhaf bir rahatlama olduğunu tarif edemezdin. On beş yıldır herkes ya senden korktu ya da seni bir şeye ikna etmeye çalıştı — bir silah, bir dosya, bir çözülmesi gereken problem olarak. Bu kadın, ilk kez, sana sadece *zaman* teklif ediyordu, karşılığında hiçbir şey istemeden.

*"Neden umursuyorsun?"* diye sordun, sesindeki merakı saklamaya çalışmadan.

*"Umursamıyorum,"* dedi, ama sesinde bir yalan yoktu, sadece dürüst bir düzeltme. *"Henüz. Ama gölgelerin içinde büyümüş biri, başka bir gölgeyi tanır. Sen benim tanıdığım bir dille konuşuyorsun, Blackwood. İstesen de istemesen de."*

---

🔀 Natasha'nın bu sözlerine nasıl karşılık vereceksin?

1️⃣ Sessiz kal, sadece bakışların bir saniye fazladan onda kalsın.
2️⃣ Sözlü olarak karşılık ver — onun da bir şey sakladığını ima et.
3️⃣ Mesafe koy, konuşmayı sonlandır, odadan çık."""
            }
            8 -> {
                // Response to Chapter 2 Choice 3 -> Up to Chapter 2 Choice 4
                val c3Text = if (choiceIs(lastUserMsg, 2, "Sözlü", "sakladığını", "gölge", "itiraf", "aynı dil")) {
                    """*"Gölgeler güzel kılıflardır Romanoff,"* dedin kısık bir sesle, gözlerinin içine bakarak. *"Ama ikimiz de biliyoruz ki gölgede durmak insanı temiz yapmaz. Sen geçmişinin izlerini ne kadar iyi saklarsan sakla, aynı dili konuştuğumuz doğru."*

Natasha'nın dudaklarında ince, neredeyse fark edilmez bir tebessüm belirdi. *"En azından yalan söylemiyorsun Blackwood. Bu Kule'de nadir bulunan bir özelliktir."*"""
                } else if (choiceIs(lastUserMsg, 3, "Mesafe", "çık", "mesafe koy", "odadan çık", "farklı dil")) {
                    """*"Farklı diller konuşuyoruz Romanoff,"* dedin mesafeli ve soğuk bir ifadeyle. Fincanı masaya bıraktın ve ona daha fazla bakmadan arkana dönüp odadan çıktın.

Natasha arkandan bakarken engel olmaya çalışmadı, gölgelerin arasındaki mesafeyi korumana saygı duydu."""
                } else {
                    """Bunun üzerine bir şey söylemedin. Ama bakışların bir saniye fazla onda kaldı, ve o da bunu fark etti — ama üstüne gitmedi, sadece kaydetti, tıpkı senin her şeyi kaydettiğin gibi.

Natasha hafifçe başını salladı ve sessizce kapıya doğru yürüdü."""
                }

                c3Text + """

---

Wanda'yla karşılaşman ise çok daha kazara oldu.

Tower'ın ortak katındaki mutfağa, herkes gittikten sonra, sırf başka bir şey yapacak bir şey bulmak için indin — belki de sadece odandan çıkmak için bir bahane arıyordun, kapalı dört duvar sana her zaman biraz fazla küçük geliyordu. O da oradaydı, tezgahın kenarında, elinde bir kupa çay, parmaklarının ucunda hâlâ o hafif kızıl ışıltı, sanki hiç tam olarak sönmüyormuş gibi.

Seni görünce irkilmedi. Bu, seni biraz şaşırttı — çoğu insan seni görünce en azından bir kez göz kırpıştırırdı, gözlerinin ağırlığından.

*"Uyuyamıyor musun?"* diye sordu, sesi yumuşak, aksanı hafif.

*"Alışkanlık değil,"* dedin, doğruyu söyleyerek. *"Uyumak, güvende hissetmeyi gerektirir. Ben pek güvende hissetmem."*

*"Burada bile mi?"* Sorusu meraklıydı, yargılamıyordu.

*"Henüz karar vermedim,"* dedin.

Başını hafifçe eğdi, sanki seni bir kitap gibi okuyormuş gibi — ama tuhaf bir şekilde, bunun rahatsız edici olmadığını fark ettin. *"Beni tanımıyorsun,"* dedi, *"ama tahmin edeyim — kayıp hissediyorsun. Buraya ait olmak seni korkutuyor, çünkü ait olduğun her şey daha önce elinden alındı."*

---

🔀 Wanda'nın bu derin içgörüsüne nasıl tepki vereceksin?

1️⃣ Şüpheci tepki ver — zihin okuma suçlaması ("Zihnimi mi okuyorsun?").
2️⃣ Kabul et — evet, kayıp hissediyorum, açıkça söyle.
3️⃣ Konuyu kapat, sert bir şekilde geri çekil."""
            }
            9 -> {
                // Response to Chapter 2 Choice 4 -> Up to Chapter 2 Choice 5
                val c4Text = if (choiceIs(lastUserMsg, 2, "Kabul", "açıkça", "itiraf", "haklısın", "kaybolmak")) {
                    """Sessizlik mutfağı kapladı. Gözlerini tezgahtaki çay kupasına indirdin ve derin bir nefes aldın.

*"Haklısın,"* dedin ilk kez bu kadar açık konuşarak. *"Ait olduğum her şey, tutunduğum her ev ellerimin arasından kayıp gitti. Kaybolmak kolay Wanda, asıl zor olan bir yere ait olmayı yeniden öğrenmek."*

Wanda'nın bakışlarında yumuşak bir sıcaklık belirdi, elindeki kupayı sıkarken başıyla onayladı. *"Biliyorum Aiden. O korkuyu ben de yaşadım. Yalnız değilsin."*"""
                } else if (choiceIs(lastUserMsg, 3, "Sert", "kapat", "sert cevap", "geri çekil", "bilmiyorsun")) {
                    """*"Aklımı okumaya çalışma,"* dedin sert ve soğuk bir tonla. Tek adımla geriye çekildin. *"Benim hakkımda hiçbir şey bilmiyorsun ve bildiğini sanma."*

Wanda öfkelenmedi, sadece gözlerindeki o hüzünlü derinlikle sana baktı. *"Özür dilerim. Sadece hissettiklerimi söyledim."*"""
                } else {
                    """Bunun ne kadar isabetli olduğu seni bir an durdurdu. *"Zihnimi mi okuyorsun?"* diye sordun.

*"Hayır,"* dedi, hafifçe gülümseyerek, ilk kez o akşam gerçek bir gülümseme gördün onda. *"Sadece dinliyorum. Bazen aynı şey gibi görünüyor ama değil."*

*"Sen de kaybettin bir şeyler,"* dedin, onun enerjisindeki o hafif, iyileşmemiş kırığı fark ederek — kendi türünden birinin başka birinde tanıyabileceği bir şey.

Gülümsemesi biraz soldu, ama tamamen kaybolmadı. *"Herkes bir şey kaybeder,"* dedi. *"Fark, onunla ne yaptığın."*"""
                }

                c4Text + """

---

Bunun üzerine bir süre sessiz kaldınız, ikiniz de mutfağın loş ışığında, ne söyleyeceğinizi bilmeden ama konuşmaya da gerek duymadan. Sonunda o çayını bitirdi, kupayı lavaboya bıraktı.

*"İyi geceler, Aiden Blackwood,"* dedi, adını ilk kez telaffuz ederken, sanki tadına bakıyormuş gibi. *"Karar neyse, umarım seni kendine daha az yalnız hissettiren bir karar olur."*

Çıktı, ve sen mutfakta yalnız kaldın, onun söylediği son cümleyi kafanda birkaç kez tekrarlarken.

Sana verdikleri oda —"misafir odası" dediler, ama kilitli değildi, ki bunun bilinçli bir seçim olduğunu anladın— New York'un ışıklarına bakıyordu. Yatağa oturmadın. Pencerenin önünde durdun, şehri izleyerek, alışkanlıkla çıkışları sayarak — pencere, kapı, acil merdiven, üç farklı ışınlanma rotası zihninde hazır.

Ama bu gece, ilk kez uzun zamandır, o rotaları hemen kullanmayı düşünmedin.

Yirmi yıl boyunca "aile" kelimesi senin için bir yara izi gibiydi — dokunulduğunda hâlâ acıyan ama artık kanamayan bir şey. Bu insanlar sana bir aile teklif etmiyorlardı, en azından açıkça değil. Ama masada oturdukların, mutfaktaki o sessizlik, Natasha'nın "bekliyorum" demesi — hiçbiri sana alışık olduğun taktiklerden değildi. Kimse seni bir şeye zorlamıyordu. Kimse senden hemen bir cevap istemiyordu.

Ve belki de asıl korkutucu olan buydu.

Kırmızı Göz'ünün gücünü, Beyaz Göz'ünün sınırlarını, ışınlanmanın seni ne kadar yorduğunu biliordun — bunlar hesaplanabilir şeylerdi, sınırları olan tehlikelerdi. Ama bu — bir masaya oturmak, bir kadının sana "gölgelerin içinde büyümüş biri başka bir gölgeyi tanır" demesi, başka birinin sana "kendine daha az yalnız hissettiren bir karar" dilemesi — bunun hiçbir sınırını bilmiordun. Ve sınırını bilmediğin hiçbir şeye güvenmemiştin şimdiye kadar.

Alnını cama dayadın, New York'un ışıkları gözlerinin önünde bulanıklaşırken.

---

🔀 Gece boyunca aldığın tüm izlenimleri pencereden New York'a bakarken nasıl değerlendiriyorsun?

1️⃣ Temkinli iyimserlik — belki bu sefer farklı olabilir düşüncesi ağır basıyor.
2️⃣ Güçlü şüphe — hâlâ kaçmayı, gitmeyi düşünüyorsun, sadece erteliyorsun.
3️⃣ Belirsiz/karışık — ne tam güven ne tam red, gerçek bir iç çatışma."""
            }
            10 -> {
                // Choice 5 Response -> Chapter 2 Ending
                val c5Text = if (choiceIs(lastUserMsg, 2, "şüphe", "kaçmayı", "şüpheci", "güvenmiyorum", "kaçmaya hazır")) {
                    """Penceredeki yansımanda gözlerinin kızıl parıltısını izledin. Yılların getirdiği şüphe bir gecede silinecek kadar zayıf değildi. Stark'ın sözleri, Rogers'ın kuralları, hatta Natasha ve Wanda'nın yaklaşımı... Hepsi birer strateji olabilirdi. Şimdilik kalıyordun ama bavulunu zihninde hiç toplamadın. İlk fırsatta, ilk yanlış adımda ışınlanıp kaybolmaya hazırdın.

Karar vermemiştin henüz. Kaçış rotaları zihninde hâlâ taze ve hazırdı.

---

📖 BÖLÜM 2 SONU — ŞARTLAR

Aiden Blackwood şartları dinledi ancak gardını tek bir an bile indirmedi.
Kule'deki ilk gecesinde kaçış planlarını zihninde taze tutarak şüpheyle bekledi."""
                } else if (choiceIs(lastUserMsg, 3, "Belirsiz", "karışık", "çatışma", "bilemiyorum", "emin değilim")) {
                    """Zihninde iki farklı Aiden çatışıyordu — beş yaşında ailesini kaybedip 20 yıldır kaçan o yalnız çocuk ile masadaki adamların dürüstlüğünü hisseden adam. Ne tam güvenebiliyordun ne de sırtını dönüp gidebiliyordun. Bu bilinmezlik, Kırmızı Göz'ün yıkıcılığından bile daha karmaşıktı.

Alnını soğuk cama dayadın. Karar vermemiştin henüz. Ama ilk kez uzun zamandır, kararı vermek için acele etmiyordun.

---

📖 BÖLÜM 2 SONU — ŞARTLAR

Aiden Blackwood şartları dinledi ve Kule'deki ilk gecesinde derin bir iç çatışmayla baş başa kaldı.
Geleceğin ne getireceğini zaman gösterecek."""
                } else {
                    """İçindeki o katı zırh ilk kez hafifçe gevşedi. New York'un gökdelenlerindeki ışıklar bir tehdit gibi değil, uzun zamandır aradığın bir sığınak gibi parıldadı zihninde. Yirmi yıldır ilk kez kaçış rotalarını hesaplamayı bıraktın. Belki de bu insanlar gerçekten farklıydı. Belki de Avengers Tower, kaçmak zorunda kalmayacağın ilk yer olabilirdi.

Karar vermemiştin henüz. Ama ilk kez uzun zamandır, kararı vermek için acele etmiyordun ve içinde küçük bir umut kıvılcımı yanıyordu.

---

📖 BÖLÜM 2 SONU — ŞARTLAR

Aiden Blackwood şartları dinledi, gücünü gösterdi ve Avenger üyeleriyle derin temaslar kurdu.
Kule'deki ilk gecesinde temkinli bir iyimserlikle kararını şekillendirdi."""
                }

                c5Text + """

Tebrikler! Bölüm 2'yi başarıyla tamamladın."""
            }
            11 -> {
                progress = progress.copy(chapterNumber = 3)
                storyProgressDao.insertOrUpdate(progress)

                val b3Full = b3Text ?: """# 📖 BÖLÜM 3: DENEME SÜRESİ"""
                b3Full + """

---

🔀 Steve'in Otuz Günlük Deneme Süresi teklifine nasıl cevap vereceksin?

1️⃣ Şartlı kabul — kendi çıkış kurallarını belirt.
2️⃣ Tereddütsüz kabul et.
3️⃣ Çok daha kısa bir süre öner ("birkaç gün")."""
            }
            12 -> {
                val c1Text = if (choiceIs(lastUserMsg, 2, "Tereddütsüz", "kabul", "tamam otuz gün", "evet", "anlaştık")) {
                    """"Tamam," dedin, sesin kendi kulağına bile tereddütsüz ve kararlı çıktı. "Otuz gün. Görelim bakalım Avengers Tower dedikleri yer ne kadar dayanıklıymış."
Steve'in yüzünde derin bir memnuniyet ve gerçek bir takdir belirdi. "Aramıza hoş geldin Aiden. Bu karardan pişman olmayacaksın."
Gözlerinin içine bakarak sözlerini tarttın. On beş yıldır ilk kez bir sözün arkasında durmaya niyetlenen adamlara denk geliyordun."""
                } else if (choiceIs(lastUserMsg, 3, "kısa", "birkaç gün", "az süre", "uzun değil", "üç gün")) {
                    """"Otuz gün çok uzun Steve," dedin mesafeli bir tonla. "On beş yıldır hiçbir yerde otuz saat bile durmadım. Birkaç gün diyelim — üç ya da beş gün. Sonrasına duruma göre bakarız."
Steve anlayışla başını salladı, seni zorlamadı. "Pekala. Gün gün ilerleyelim. Sınırlarına saygı duyarım. İster üç gün olsun ister otuz, burada olduğun sürece bizim müttefikimizsin."
Mesafeli tavrını koruyarak başınla onayladın."""
                } else {
                    """"Tamam," dedin, sesin kendi kulağına bile garip geldi, bu kadar kolay çıktığı için. "Otuz gün. Ama kendi şartlarımla. İstediğim an kapıdan çıkarım ve kimse önüme geçmeye çalışmaz."
Steve'in yüzünde hafif, gerçek bir gülümseme belirdi — kutlama değil, sadece memnuniyet. "Anlaştık Blackwood. Biz hapishane işletmiyoruz. Kapı daima açık."
Steve'in netliği göğsündeki o eski savunma zırhını bir anlığına hafifletti."""
                }

                c1Text + """

Steve tabletini eline aldı, ekranı hafifçe kaydırarak sana baktı.
*"İyi. O zaman seni ekiple tanıştıralım, resmi olarak. Ve —"* tabletine bakıp devam etti, *"— birkaç şey netleştirmemiz gerekiyor. Yeteneklerinin sınırlarını bilmemiz lazım, sadece merak değil, güvenlik için. Antrenman salonunda bir değerlendirme yapabilir miyiz?"*

İçinde bir şey gerildi otomatik olarak — *değerlendirme*, *test*, bu kelimeler sende hep aynı tepkiyi uyandırırdı, laboratuvarları, dosyaları, seni bir "vaka" olarak gören gözleri hatırlatarak. Ama Steve'in ses tonunda o eski soğukluk yoktu.

*"Kontrollü olacak,"* diye ekledi Steve, senin yüzündeki anlık gerilimi fark ederek. *"Sen ne kadar göstermek istersen o kadar. Kimse seni zorlamayacak."*

---

🔀 Antrenman salonundaki değerlendirmeyi nasıl kabul edeceksin?

1️⃣ Temkinli kabul et. ("Görelim... ama sınırlarımı ben belirlerim.")
2️⃣ İstekli/meraklı kabul et. ("Ekibin sınırlarını ve senin dövüş stilini merak ediyorum.")
3️⃣ Reddet, sadece sözlü açıklamayla yetin."""
            }
            13 -> {
                val c2Text = if (choiceIs(lastUserMsg, 2, "İstekli", "merak", "meraklı", "görmek istiyorum", "izlemek")) {
                    """"Görelim," dedin, gözlerinde meraklı ve meydan okuyan bir pırıltıyla. "Dürüst olmak gerekirse Kaptan Amerika'nın dövüş stilini ve ekibin kapasitesini canlı izlemeyi merak ediyordum zaten."
Steve hafifçe sırıttı, meydan okumanı memnuniyetle karşıladı: "Seni hayal kırıklığına uğratmamaya çalışırım Blackwood. Bakalım efsaneler kadar hızlı mısın."
Birlikte koridordan aşağı, güçlendirilmiş antrenman katına doğru adımladınız."""
                } else if (choiceIs(lastUserMsg, 3, "Reddet", "sözlü", "gerek yok", "teorik", "anlatırım")) {
                    """"Fiziksel bir teste gerek yok," dedin kollarını kavuşturarak. "Yeteneklerimi teorik olarak anlatırım, bu güvenlik için yeterli olur."
Steve hafifçe gülümsedi. "Teori güzeldir ama antrenman salonunda kahve ve ekip var. Sadece bir tur görmek bile şüpheleri siler. Gel, sadece ortamı gör, zorlama yok."
Steve'in ısrarcı ama dostça davetiyle antrenman salonuna doğru ilerlediniz."""
                } else {
                    """"Görelim bakalım," dedin, sesindeki zırhı koruyarak. "Ama sınırlarımı ben belirlerim Steve. Dur dediğim an her şey durur."
Steve başıyla onayladı: "Söz. Kontrol tamamen sende."
Steve öne düştü ve Kule'nin alt katlarındaki devasa antrenman alanına indiniz."""
                }

                c2Text + """

---

## ANTRENMAN SALONU

Antrenman salonu, beklediğinden çok daha büyüktü — güçlendirilmiş çelik duvarlar, yüksek enerji emici paneller, tavanda yüksek hızlı tarama kameraları ve köşede Thor'a ait antika görünümlü hedef büstleri.

Steve, Natasha ve şaşırtıcı bir şekilde Wanda da oradaydı. Wanda kenarda duruyor, kollarını kavuşturmuş, ilgisi uyanmış bir şekilde izliyordu. Bir de tanımadığın uzun boylu, gözlüklü bir adam vardı — elinde dijital bir biyometrik tablet.

*"Bruce,"* diye tanıttı kendini adam. *"Bruce Banner. Sadece verileri izliyorum, endişelenme."*

Steve salonun ortasına doğru ilerledi, eldivenlerinin kayışlarını sıktı.
*"Basit başlayalım,"* dedi Steve, sana dönerek. *"Fiziksel güç, hız, refleksler ve dayanıklılık. Benimle. Kaptan Amerika'ya karşı bir tur. Ne kadar ileri gitmek istersen o kadar."*

Steve kalkanını koluna takıp dövüş pozisyonu aldı. Bütün ekip ve Bruce Banner gözlerini sana çevirdi.

---

🔀 Steve Rogers'a karşı dövüşte gücünü nasıl ayarlayacaksın?

1️⃣ Tam geri tut. (Kontrollü, Steve'e zarar vermeden hızını ve iyileşmeni göster)
2️⃣ Biraz daha zorla ama yenme. (Sınırlarını zorla, Steve'in savunmasını sına)
3️⃣ Hiç geri tutma, kazanmaya çalış."""
            }
            14 -> {
                val c3Text = if (choiceIs(lastUserMsg, 3, "Hiç geri tutma", "kazanmaya", "tam güç", "geri tutma", "sınır yok")) {
                    """Geri tutmadın. Kırmızı Göz'ünün sarsıcı ivmesi gözlerinde alevlendi! Salondaki hava basıncı aniden düştü, zemin titredi. Saniyeden kısa bir sürede mavi ve kırmızı bir kuantum çizgisi halinde Steve'in üzerine atıldın. Steve kalkanını kaldırmaya fırsat bulamadan kalkanın kenarına indirdiğin kinetik şok dalgası kalkanı yana savurdu ve elini Steve'in boğazının bir santim önünde durdurdun!

Salonda derin bir sessizlik oldu. Bruce Banner dehşetle ve hayranlıkla tabletine notlar aldı. Steve yutkunarak doğruldu ve takdirle gülümsedi: "Muazzam bir ivme... Hızın kalkanımdan bile önce ulaşıyor. Kazandın Blackwood."
Natasha etkilenmiş bir şekilde mırıldandı: "Sadece hızlı değil, dövüş geometrisini anında yok ediyor.""""
                } else if (choiceIs(lastUserMsg, 2, "zorla", "sınıra çıkar", "maksimum", "sonuna kadar")) {
                    """Gözlerinde Kırmızı Göz'ün hafif ivmesi parıldadı. Hızını ve reflekslerini tam sınıra çıkardın! Steve'in kalkan hamlesini saniyenin onda birinde savuşturup arkasına geçtin ve sırtına kontrollü ama güçlü bir darbe indirdin. Steve kalkanını son anda arkasına çevirip darbeni güçlükle göğüsledi, ayakları güçlendirilmiş zeminde iki metre geriye kaydı.

Steve derin bir nefes alıp gülümsedi: "İşte bu gerçek bir refleks testi. Savunmamı bu kadar zorlayan az insan gördüm."
Natasha gözlerini kısarak mırıldandı: "Mükemmel bir zamanlama ve fiziksel kontrol."
Bruce Banner tabletindeki grafiklere bakarak şaşkınlıkla notlar aldı."""
                } else {
                    """Geri tuttun. Steve hamle yaptı — kalkanı havayı yararak sana doğru savruldu. Ama senin için zaman adeta yavaşladı. Işınlanmaya bile gerek duymadan, sadece vücut reflekslerinle kalkanın altından süzüldün. Steve'in hamlesi boşa çıktı. İkinci hamlesinde kalkanın kenarı omzuna sertçe çarptı, ama bir saniye içinde yaralanan dokularının mavi kıvılcımlarla kendi kendini onardığını herkes gördü.

*"Ciddi yaralar dakikalar sürer,"* dedin sakince. *"Ölümcül olmayan her şey saniyeler içinde kapanır."*
Natasha kenardan hafif, takdir dolu bir ıslık çaldı. Steve ise kalkanını indirip doğruldu: "Hızın ve hücresel iyileşmen inanılmaz. Kendini harika kontrol ediyorsun.""""
                }

                c3Text + """

Steve terini silip salondaki güçlendirilmiş enerji panellerine doğru yürüdü.
*"Fiziksel kapasiteni gördük,"* dedi Steve, panelleri göstererek. *"Şimdi sıra enerji tarafında. Sadece görmek için — küçük ölçekte, güvenlik protokolleriyle. Bu paneller yüksek wattlı enerjiyi emebiliyor. Seni ya da odayı riske atmadan kozmik güç çıktını ölçebiliriz."*

Stark'ın sesi interkomdan duyuldu: *"Banner ekranları açtı. Göster bakalım elimizde ne var Kozmik Gezgin."*

---

🔀 Enerji testinde panellere ne seviyede güç uygulayacaksın?

1️⃣ Orta seviye göster (kontrollü, hedefli enerji dalgası).
2️⃣ Minimum göster (sadece hafif bir kıvılcım dalgası).
3️⃣ Neredeyse tam kapasiteye yakın göster (güçlü bir patlama)."""
            }
            15 -> {
                val c4Text = if (choiceIs(lastUserMsg, 2, "Minimum", "az", "minimum güç", "cimri", "kıvılcım")) {
                    """Elini kaldırdın ve panellere sadece parmak ucundan minik, zararsız bir mavi kıvılcım dalgası fırlattın. Paneldeki ibre hafifçe kıpırdadı.

*"Fazlasına gerek yok,"* dedin ellerini cebine sokarak. *"Gücümü şov malzemesi yapmayı sevmem."*
Stark interkomdan mırıldandı: "Cimri çıktı bizimki... Ama o kadarlık kıvılcımda bile frekans yoğunluğu korkutucu. Biyometrik imzan benzersiz."
Steve gizemini korumana saygı duyarak başını salladı."""
                } else if (choiceIs(lastUserMsg, 3, "tam kapasite", "tüm güç", "tam gaz", "patlama", "devasa")) {
                    """Elini kaldırdın ve gözlerin Kırmızı Göz'ün aleviyle parladı! Panellere doğru devasa bir kozmik enerji patlaması gönderdin! Bütün antrenman salonu sarsıldı, duvar panelleri kırmızı alarmlarla öttü, Stark'ın tabletindeki ölçüm grafikleri tavan yaptı!

Stark heyecanla bağırdı: "Muazzam bir çıktı! Bu çocuk adeta yürüyen bir reaktör! Sayılar büyüleyici!"
Wanda etkilenmiş bir şekilde geri çekildi, Bruce Banner ise şaşkınlıkla gözlüklerini düzeltti."""
                } else {
                    """Elini kaldırdın, ve bu sefer sadece bir ışık küresi değil, odaklanmış gerçek bir enerji dalgası fırlattın. Panel titredi, üzerindeki mavi gösterge çizgileri hızla yükseldi ve sistem fanları yüksek devirde çalışmaya başladı.

*"Bu daha orta seviyem,"* dedin sakince.
Wanda ekrana bakarak *"Bu ölçüm bina seviyesinden fazla bir potansiyel gösteriyor,"* dedi.
Bruce Banner ise *"Enerji imzan bilinen tüm kategorilerin ötesinde, tamamen kendine has,"* diye ekledi."""
                }

                c4Text + """

---

## ARADA BİR MOLA

Antrenman bittikten sonra ekip üstünü değiştirdi. Natasha yanına geldi: *"İyi iş çıkardın Blackwood. Güç, ne zaman ve ne kadar kullanılacağını bilmekle anlamlı hale gelir."*

Öğleyin Kule'nin ortak kafeteryasında büyük masaya oturdunuz. Sam Wilson (Falcon) elinde tepsisiyle masaya geldi. Seni süzüp genişçe gülümsedi.

*"Demek Kule'nin yeni efsanesi sensin,"* dedi Sam. *"Steve seni antrenmanda öve öve bitiremedi. 'Işık hızında ve kalkanımı zorlayabiliyor' diyor. Umarım mutfaktaki kahve makinesini ışınlayıp ortadan kaybetmezsin!"*

Masadaki herkes —Steve, Natasha, Wanda, Bruce— hafifçe güldü ve hepsi senin vereceğin tepkiyi bekledi.

---

🔀 Öğle yemeğinde Sam Wilson'ın şakasına nasıl tepki vereceksin?

1️⃣ Kuru bir espriyle karşılık ver. (Masa kahkahaya boğulsun)
2️⃣ Sessiz kal, sadece hafifçe gülümse.
3️⃣ Şakayı ciddiye al, savunmaya geç."""
            }
            16 -> {
                val c5Text = if (choiceIs(lastUserMsg, 3, "ciddiye", "savunma", "ciddi", "savunmaya geç", "şakayı ciddiye")) {
                    """"Cihazlarla ya da şakalarla ilgilenmiyorum Wilson," dedin soğuk ve ciddi bir tonda.
Masada anlık bir sessizlik oldu. Sam ellerini kaldırıp gülümsedi: "Pekala dostum, sadece havayı yumuşatmaya çalışıyordum. Sorun yok." Steve araya girerek ortamı dengelendi."""
                } else if (choiceIs(lastUserMsg, 2, "Sessiz", "sessiz kal", "gülümse", "sakin kal")) {
                    """Sessiz kaldın, ama dudaklarında hafif, mesafeli bir gülümseme belirdi. Tepkisizliğin ve sakinliğin Sam'in şakasını tatlı bir saygı havasına dönüştürdü.
Sam sandalyesini çekip oturdu: "Sessiz tipleri severim. Saygılar dostum." Ekip yemeğe neşeyle devam etti."""
                } else {
                    """"Kahveyi değil ama seni Kule'nin çatısına ışınlayabilirim Wilson," dedin kuru ve ciddi bir tonda.
Masa bir anda kahkahaya boğuldu! Sam elini kalbine koyup taklit yaptı: "Tamam, tamam, geri çekiliyorum! Adam tehlikeli çıktı!" Yıllar sonra ilk kez bir masada gülmenin ve kabul görmenin tadını çıkardın."""
                }

                c5Text + """

---

## ALARM & S.H.I.E.L.D. TEHDİDİ

Öğleden sonra Kule'nin kırmızı acil durum alarmları aniden çalmaya başladı! Kırmızı ışıklar koridorlarda dönerken Stark'ın sesi interkomdan panikle yükseldi:
*"Millet! S.H.I.E.L.D.'den General Ross destekli ağır bir operasyon ekibi Kule'nin alt kapısında! Işınlanma enerjini ve kozmik imzanı takip etmişler. Seni teslim almadan gitmeyeceklerini söylüyorlar!"*

İçinde 20 yıllık kaçış mekanizması anında tetiklendi — *bulundun, hemen kaç!* Parmak uçlarında mavi kıvılcımlar çatırdamaya başladı.
Steve hızla önüne geçti, ellerini kaldırdı: *"Kaçmana gerek yok Blackwood! Sen bu Kule'nin çatısı altındasın. Bu artık bizim sorunumuz!"*
Natasha gözlerinin içine bakarak sertçe ekledi: *"Şimdi kaçarsan suçlu olduğunu kabul etmiş olursun. Kal ve arkamızda dur!"*

---

🔀 S.H.I.E.L.D. Alarmları çalarken ne yapacaksın? (DALLANMA NOKTASI)

1️⃣ Kal, hiç ışınlanma. (Kule'de kal ve ekibe güvenmeyi seç)
2️⃣ Refleksle çatıya ışınlan, birkaç dakika sonra kendi kararınla geri dön. (Kısa kaçış)
3️⃣ Tümünü geride bırakıp uzağa ışınlan. (Büyük kaçış)"""
            }
            17 -> {
                val c6Choice = lastUserMsg
                val isShortEscape = c6Choice.contains("2") || c6Choice.contains("çatıya") || c6Choice.contains("Kısa")
                val isBigEscape = c6Choice.contains("3") || c6Choice.contains("uzağa") || c6Choice.contains("Büyük")

                progress = if (isBigEscape) {
                    progress.copy(currentBranch = "kacis_thor", flightInstinct = progress.flightInstinct + 2, trustAvengers = "leaning_negative")
                } else if (isShortEscape) {
                    progress.copy(currentBranch = "kisa_kacis", flightInstinct = progress.flightInstinct + 1, wandaBond = progress.wandaBond + 1)
                } else {
                    progress.copy(currentBranch = "main", trustAvengers = "leaning_positive")
                }
                storyProgressDao.insertOrUpdate(progress)

                val outcomeText = if (isBigEscape) {
                    val part1 = b3Kacis ?: """Onları dinlemedin..."""
                    val part2 = b3Thor ?: """ÜÇ GÜN SONRA..."""
                    part1 + "\n\n---\n\n" + part2
                } else if (isShortEscape) {
                    b3KisaKacis ?: """Natasha'nın sözleri kulağına ulaştı ama yirmi yıllık refleksin kelimelerden hızlı hareket etti! Bir mavi ışık patlamasıyla Kule'nin en üst heliped çatısına ışınlandın!"""
                } else {
                    """Işınlanmadın. Elindeki mavi kıvılcımları yavaşça söndürdün. Yirmi yıllık kaçış refleksini ilk kez bastırdın ve Kule'de kaldın.

Steve ve Natasha aşağı inip S.H.I.E.L.D. General Ross ve ekibini Avengers yetkisiyle geri çevirdi. Sen ve Wanda yüksek cam pencereden onları izlediniz. Wanda yanına gelip fısıldadı: *"Bazen kalmak, kaçmaktan çok daha büyük bir cesaret gerektirir. Doğru olanı yaptın Aiden."* Akşam olduğunda çatıya çıktın."""
                }

                outcomeText + """

---

## RECONVERGENCE — Çatı Sahnesi

Gece New York'un üzerine çöktü. Bütün şehir binlerce ışıkla ışıldıyordu.
Kule'nin heliped çatısına çıktın. Soğuk gece rüzgarı yüzüne vuruyordu.
Natasha gölgelerin arasından süzülüp yanındaki demirliklere yaslandı.

*"Kule'de ilk gecen,"* dedi Natasha, şehri izleyerek. *"New York ayaklarının altında... Nasıl hissediyorsun Aiden? Kalmak seni korkutuyor mu, yoksa alışıyor musun?"*

---

🔀 Çatıda Natasha seni bulduğunda ona karşı dürüstlüğün ne seviyede olacak?

1️⃣ Tam dürüst cevap ver. ("Korkutucu... Kalmak, kaybedecek bir şey biriktirmek demek.")
2️⃣ Yarım dürüst — şakayla hafiflet. ("Manzara güzel Romanoff, kaçmıyorum.")
3️⃣ Kapan, yüzeysel cevap ver. ("Sadece hava alıyordum, sorun yok.")"""
            }
            18 -> {
                val c7Text = if (choiceIs(lastUserMsg, 3, "Kapan", "yüzeysel", "hava alıyorum", "sorun yok")) {
                    """"Sadece hava alıyordum Romanoff. Endişelenecek bir şey yok," dedin mesafeli ve soğuk bir tonda.
Natasha başını salladı, zorlamadı: "Pekala. Sınırlarına saygı duyarım. Ama burada yalnız olmadığını unutma.""""
                } else if (choiceIs(lastUserMsg, 2, "Yarım", "şakayla", "kaçmıyorum", "manzara güzel")) {
                    """"Manzara güzel Romanoff. Endişelenme, bu sefer kaçmıyorum," dedin hafif bir tebessümle.
Natasha hafifçe gülümsedi: "Seni takip etmiyordum zaten. Sadece çatı havası iyi gelir. Otuz günün var, bu hissin tadını çıkar.""""
                } else {
                    """"Korkutucu," dedin dürüstçe. "Kaçmak kolaydır. Ama kalmak... bir yerlere kök salmak... kaybedecek bir şey biriktirmek demek."
Natasha New York ışıklarına bakarak devam etti: "Ben de Kızıl Oda'dan ayrıldıktan sonra tam olarak bunu hissettim. Kaybedecek şeylerin olması seni zayıflatmaz Blackwood. Onlar seni korumak için savaşacağın nedenlere dönüştürür.""""
                }

                c7Text + """

*"Otuz günün var,"* dedi Natasha ayağa kalkarken. *"Gör bakalım neye benziyor kalmak. İyi geceler Blackwood."*

Natasha ayağa kalkıp içeri girdi. Çatıda yalnız kaldın.
Cebinden gümüş kolye ucunu çıkardın — yirmi yıl önceki patlamadan ailesinden kalan tek hatıra. Ay ışığı kolyenin üzerinde parıldadı.

---

🔀 Kolye ile baş başa kaldığında zihnindeki iç ses nasıl bir kararla şekillenecek?

1️⃣ Kolyeyi elinde tutup umutla düşün. (Belki bu sefer bir şeyleri kaybetmeden tutabilirsin)
2️⃣ Kolyeyi hızla cebine geri koy, düşünceyi bastır. (Duygusal zayıflığa izin verme)
3️⃣ Kolyeye uzun uzun bak, geçmişe dair kısa bir anı/flashback zihninde canlansın."""
            }
            19 -> {
                val c8Text = if (choiceIs(lastUserMsg, 2, "cebine", "bastır", "cebine koy", "duygu bastır", "zayıflık")) {
                    """Kolyeyi hızla cebine geri koydun ve duygusal zayıflığa geçit vermedin. Soğukkanlı zırhını koruyarak Kule'ye ve yeni odana doğru adım attın.

---

📖 BÖLÜM 3 SONU — DENEME SÜRESİ

Aiden Blackwood 30 günlük deneme süresine adım attı, duygularını ve gardını kontrol altında tutarak geceyi tamamladı."""
                } else if (choiceIs(lastUserMsg, 3, "flashback", "bak", "geçmişe bak", "uzun uzun", "anı")) {
                    """Kolyeye bakarken 20 yıl önceki çocukluk evin ve alevlerin arasındaki o patlama anı gözlerinin önünden geçti. Geçmişin acısını kabullenerek Avengers Kulesi'nde yeni bir sayfa açtın.

---

📖 BÖLÜM 3 SONU — DENEME SÜRESİ

Aiden Blackwood geçmişinin anılarıyla yüzleşti ve Avengers Kulesi'nde 30 günlük deneme süresine adım attı."""
                } else {
                    """Kolyeyi avucunda sıktın. Yıllardır ilk kez içindeki o karanlık şüphe yerini umuda bıraktı. Belki de bu sefer bir şeyleri kaybetmeden tutabilirdin. Geceye gülümseyerek Kule'ye adım attın.

---

📖 BÖLÜM 3 SONU — DENEME SÜRESİ

Aiden Blackwood 30 günlük deneme süresini kabul etti, Avengers ekibiyle ilk bağlarını kurdu ve kolyeyi elinde tutarak umut dolu bir kararla geceyi tamamladı."""
                }

                c8Text + """

Tebrikler! Bölüm 3'ü başarıyla tamamladın."""
            }
            // ═══════════════════════════════════════════════════════════════
            // BÖLÜM 4: İLK GÖREV
            // ═══════════════════════════════════════════════════════════════
            20 -> {
                progress = progress.copy(chapterNumber = 4)
                storyProgressDao.insertOrUpdate(progress)
                val b4Text = loadAssetText("Bolum4_IlkGorev.md")
                    ?: "# 📖 BÖLÜM 4: İLK GÖREV\n\nDeneme süresinin yedinci günüydü."

                b4Text + """

---

🔀 Fury'nin göreve katılmak isteyip istemediğini sorduğu an — ne yapacaksın?

1️⃣ Hemen kabul et: "Varım." (Kısa, kararlı)
2️⃣ Şartlı kabul: "Giderim ama kendi kurallarımla."
3️⃣ Bir tur soru sor önce — depoyu, içinde ne olduğunu, ekibin planını öğren."""
            }

            21 -> {
                val isImmediate = choiceIs(lastUserMsg, 1, "Varım", "hemen", "kabul", "gidiyorum")
                val isConditional = choiceIs(lastUserMsg, 2, "şartlı", "kurallarımla", "kendi kuralım", "ama")
                progress = if (isImmediate) progress.copy(trustAvengers = "positive")
                           else if (isConditional) progress.copy(mysteryFactor = progress.mysteryFactor + 1)
                           else progress.copy(steveTrust = progress.steveTrust + 1)
                storyProgressDao.insertOrUpdate(progress)

                val resp = if (isImmediate) {
                    """*"Varım,"* dedin. Tek kelime, ama odadaki ağırlığı birkaç cümleden fazlaydı.

Steve'in gözlerinde kısa bir şaşkınlık geçti — beklemiyordu bu kadar hızlı. Sonra başını salladı, sakin ve ciddi: *"Tamam. Saat dörtte aşağıda."*

Natasha seninle çıkarken fısıldadı: *"İlk kez 'varım' diyorsun. Nasıl hissettiriyor?"*

Cevap vermedin. Ama hissin adını içinde biliyordun: *ağır*. İyi anlamda ağır — boş lafın değil, gerçek bir şeyin ağırlığı."""
                } else if (isConditional) {
                    """*"Giderim,"* dedin, *"ama kendi kurallarımla. Birinin arkasında saklanmıyorum, birini korumaya zorlanmıyorum ve durma kararı bende."*

Fury bir an baktı. Steve daha hızlı cevapladı: *"Kabul. Ekip içinde koordinasyon şart ama taktik kararlar serbest."*

Fury hologramda omuz silkti gibi yaptı — bu onun onayıydı demek ki.

Sam Wilson alçak sesle mırıldandı: *"Tanrım bu adam müzakereci olabilirdi."*"""
                } else {
                    """Masaya eğildin. *"Deponun planı var mı? İçeride kaç kişi bekleniyor? Alıcı tespit edildi mi?"*

Fury ilk kez doğrudan sana baktı — tek gözü, değerlendirici. *"İstihbarat sınırlı. Depoda en fazla sekiz kişi, ağır silahlı. Alıcı bilinmiyor."*

*"Bilinmiyorsa tuzak olabilir,"* dedin.

Natasha hafifçe başını eğdi. Steve'in yüzünde ince bir "haklı" ifadesi belirdi.

Fury: *"Bu yüzden sizi gönderiyorum. Soru mu bitti?"*"""
                }

                resp + """

---

Sabahın dördü yaklaşıyordu. Operasyon hazırlığı için antrenman salonuna indik.

Natasha ekipman kontrol ederken sana baktı: *"Depoya girişte farklı rotalar alacağız. Sen ve ben doğu girişinden, Steve ve Sam kuzeyden. Wanda dışarıda yedek. Eğer bir şey ters giderse — işaret ver, bekletme."*

---

🔀 Operasyon briefinginde kendine nasıl bir rol belirleyeceksin?

1️⃣ Keşif önü — ilk sen gir, koridorları tara, sonra ekibi çağır.
2️⃣ Natasha ile eş zamanlı giriş — yan yana, birbirinizi kapsayarak.
3️⃣ Geride kal, tüm takımı izle — büyük resmi sen gör."""
            }

            22 -> {
                val isScout = choiceIs(lastUserMsg, 1, "Keşif", "önden", "ilk ben", "tek gir", "önce gir")
                val isSync = choiceIs(lastUserMsg, 2, "Natasha", "eş zamanlı", "yan yana", "birlikte")
                progress = if (isScout) progress.copy(mysteryFactor = progress.mysteryFactor + 1)
                           else if (isSync) progress.copy(natashaBond = (progress.natashaBond ?: 0) + 1)
                           else progress.copy(steveTrust = progress.steveTrust + 1)
                storyProgressDao.insertOrUpdate(progress)

                val roleText = if (isScout) {
                    """*"Ben önden girerim,"* dedin. *"İçeriyi temizlerim, siz gelin."*

Natasha kaşını kaldırdı: *"Tek başına fazla risk."*

*"Tek başına daha hızlı,"* dedin.

Steve itiraz etmek istedi ama Natasha onu durdurdu: *"Tamam. Ama iletişimi kesme."* Earpiece'i uzattı, sessizce.

Deponun karanlığında yalnız ilerlerken fark ettin: yirmi yıldır böyle yürümüştün. Yalnız, sessiz, önceden. Ama şimdi kulaklıktan Natasha'nın nefesini duyabiliyordun — ve bu garip biçimde, daha az yalnız hissettirdi."""
                } else if (isSync) {
                    """*"Natasha ile girerim,"* dedin.

Natasha kısa bir bakış attı — sürpriz değil, onay. *"İyi. Doğu kapısında buluşuyoruz, içeride soldan süpürüyoruz."*

Deponun karanlığında yanyana ilerlediğinizde fark ettin: Natasha'nın adımları seninle eşleşiyordu. Bilinçsiz bir senkronizasyon, yıllarca başkalarıyla çalışmış birinin kas hafızası. Sen ise bu tür koordinasyonu unutmuştun — ya da hiç tam öğrenmemiştin.

Ama bu gece, doğal geldi."""
                } else {
                    """*"Ben dışarıdan izlerim,"* dedin. *"Hepinizi aynı anda görebilirim. Bir şey gördüğümde anında söylerim."*

Steve başını salladı: *"Taktiksel genel görüş — iyi düşünce. Ama tehlike anında müdahale edebiliyor musun hızla?"*

*"Işınlanıyorum,"* dedin.

Sam Wilson: *"Haklı nokta."*

Operasyon boyunca tepeden tüm hareketi izledin. Ekibin görmediği açıları sen gördün — iki kez erken uyarı verdin. İkisi de hayat kurtardı."""
                }

                roleText + """

---

Depo içi — sabahın dördü kırk beş.

Yük konteynerlerinin arkasına sinmiş dört kişi. Teslim henüz başlamamış, alıcı gelmemiş. İdeal zamanlama.

Ama o an deponun arka bölümünden bir ses geldi — beklenmemiş, plana dahil olmayan.

Wanda interkomdan: *"Aiden. Depoda başka bir enerji imzası var. Kozmik değil ama... karanlık. Bilmediğimiz bir şey."*

---

🔀 Beklenmedik enerji imzasına nasıl tepki vereceksin?

1️⃣ Ekibi dur — önce imzayı araştır, sonra devam.
2️⃣ Planı değiştirme, operasyonu tamamla, imzayı sonra araştır.
3️⃣ Tek başına imzaya doğru git, ekip planı sürdürsün."""
            }

            23 -> {
                val isStop = choiceIs(lastUserMsg, 1, "dur", "araştır", "bekle", "durdur", "önce bak")
                val isContinue = choiceIs(lastUserMsg, 2, "planı değiştirme", "devam", "sonra", "operasyonu tamamla")
                progress = if (isStop) progress.copy(steveTrust = progress.steveTrust + 1)
                           else if (isContinue) progress.copy(tonyAffinity = progress.tonyAffinity + 1)
                           else progress.copy(mysteryFactor = progress.mysteryFactor + 2)
                storyProgressDao.insertOrUpdate(progress)

                val reactionText = if (isStop) {
                    """*"Dur,"* dedin interkomdan. Ses çıkmadı ama hepsinin adımları yavaşladığını hissetttin.

Steve: *"Blackwood?"*

*"Wanda'nın dediği imza. Bilmediğimiz bir şey içerideyse, kör ilerlemeyelim."* Bir saniye bekledin. *"Üç dakika ver bana."*

İmzanın kaynağına yaklaştığında anladın: deponun alt katında kapalı bir kasa odası, ve içinde — criyojenik bir muhafaza tüpü. Üzerinde HYDRA arması yoktu. Üzerinde başka bir şey vardı: eski Sovyet askeri damgası.

Steve arkanızda seslendi: *"Bu plana dahil değildi."*

*"Biliyorum,"* dedin."""
                } else if (isContinue) {
                    """*"Planı bozmuyoruz,"* dedin. *"Operasyonu tamamlıyoruz, sonra bakıyoruz."*

Natasha: *"Onaylıyorum. İmza sabitse bekleyebilir."*

HYDRA ekibi etkisiz hale getirildi — hızlı, temiz, plana uygun. Sam bir el bağladı bile.

Ama teslim kutuları açılınca içlerinden biri farklıydı. Silah değil, bilgisayar sürücüsü. Şifreli, Sovyet imzalı.

Stark aşağıda inceledi: *"Bu HYDRA'dan eski. Çok eski. Ve sadece bir kişinin biyometrik imzasıyla açılıyor."*

Sana baktı.

*"Seninle eşleşiyor Blackwood."*"""
                } else {
                    """*"Ben imzaya gidiyorum,"* dedin. *"Siz planı sürdürün."*

Sessizlik.

Natasha: *"Aiden—"*

*"İki dakika."*

Deponun arka bölümü karanlıktı, havasız, uzun zamandır kimsenin girmediği türden. Köşede bir kasa odası, kapısı aralık.

İçeride oturan adam — orta yaşlı, saçları ağarmış, elleri titriyor — seni görünce ayağa kalkmadı. Sadece: *"Nihayet,"* dedi. Rusça değildi, Türkçeydi. *"Seni yirmi yıldır bekliyordum."*"""
                }

                reactionText + """

---

Operasyon tamamlandı. Sabah altıda Tower'a döndünüz.

Silahlar güvence altına alındı, HYDRA ekibi teslim edildi. Fury brifing notlarını onayladı.

Ama kasa odasındaki bulgu — ne olursa olsun — hâlâ yanınızdaydı.

Steve toplantı odasında sana baktı: *"İlk operasyon. Nasıldı?"*

---

🔀 Steve'in sorusuna nasıl cevap vereceksin?

1️⃣ Dürüst: "Düşündüğümden farklıydı. Daha gerçekti."
2️⃣ Kısa: "Bitti. Bu yeterli."
3️⃣ Soru ile karşılık ver: "Kasa odasındaki Sovyet dosyasını araştırdınız mı?"
"""
            }

            24 -> {
                val isHonest = choiceIs(lastUserMsg, 1, "Dürüst", "farklıydı", "gerçekti", "düşündüğümden")
                val isShort = choiceIs(lastUserMsg, 2, "Bitti", "kısa", "yeterli", "tamam")
                progress = if (isHonest) progress.copy(steveTrust = progress.steveTrust + 2)
                           else if (isShort) progress
                           else progress.copy(mysteryFactor = progress.mysteryFactor + 1)
                storyProgressDao.insertOrUpdate(progress)

                val steveResp = if (isHonest) {
                    """"Düşündüğümden farklıydı," dedin, sesin kendi kulağına bile beklenmedik çıktı. "Daha gerçekti. Dosyalarda okuduğun bir şeyle yan yana yürümek farklı."

Steve'in yüzünde bir şey yumuşadı — onay değil, anlayış. "Evet. Her zaman öyle olur." Bir saniye durakladı. "Tekrar gelmek ister misin?"

Cevap vermeden önce düşündün. Uzun düşündün.

"Evet," dedin."""
                } else if (isShort) {
                    """"Bitti. Bu yeterli," dedin düz bir tonla.

Steve başını salladı — zorlamadı. Ama çıkarken omzuna hafifçe dokundu. Sözün olmadığı türden bir onay.

Natasha kapıda bekliyordu. "İyi iş," dedi, sadece bu kadar. Onun ağzından bu iki kelime fazlasıydı."""
                } else {
                    """"Sovyet dosyasını araştırdınız mı?" dedin doğrudan.

Steve gözlerini kıstı. "Stark üzerinde çalışıyor. Senin biyometrik imzanla eşleşmesi..."

"Tesadüf değil," dedin.

"Hayır," diye onayladı Steve. "Değil." Masaya oturdu. "Blackwood, bu operasyon seni bulmak için kurulmuş olabilir. HYDRA'nın değil — ama birilerinin."

Oda soğudu."""
                }

                steveResp + """

---

📖 BÖLÜM 4 SONU — İLK GÖREV

Aiden Blackwood ilk operasyonunu tamamladı.
Kaçmak yerine kaldı. Savaştı. Ve geri döndü.
Kasa odasındaki Sovyet dosyası hâlâ yanıt bekliyordu.

Tebrikler! Bölüm 4'ü başarıyla tamamladın."""
            }

            // ═══════════════════════════════════════════════════════════════
            // BÖLÜM 5: KIRMIZI BUZ
            // ═══════════════════════════════════════════════════════════════
            25 -> {
                progress = progress.copy(chapterNumber = 5)
                storyProgressDao.insertOrUpdate(progress)
                val b5Text = loadAssetText("Bolum5_KirmiziBuz.md")
                    ?: "# 📖 BÖLÜM 5: KIRMIZI BUZ\n\nOperasyon sırasında bir şeyler ters gitti."

                b5Text + """

---

🔀 Elias Voss sana "Kaç" dediğinde ne yaparsın?

1️⃣ Dur, ona bak — kaç kelime söyle, tanımaya çalış.
2️⃣ Saldır, diyalog yok — operasyon önce gelir.
3️⃣ Beyaz Göz'ü aç — zihnini oku, kim olduğunu anlamaya çalış."""
            }

            26 -> {
                val isTalk = choiceIs(lastUserMsg, 1, "dur", "bak", "söyle", "tanı", "konuş")
                val isAttack = choiceIs(lastUserMsg, 2, "saldır", "operasyon", "diyalog yok", "vur")
                val isMind = choiceIs(lastUserMsg, 3, "Beyaz Göz", "zihin", "oku", "anla")
                progress = if (isTalk) progress.copy(wandaBond = progress.wandaBond + 1)
                           else if (isAttack) progress.copy(flightInstinct = progress.flightInstinct - 1)
                           else progress.copy(mysteryFactor = progress.mysteryFactor + 2)
                storyProgressDao.insertOrUpdate(progress)

                val vossResp = if (isTalk) {
                    """Durdun.

O da durdu.

*"Kim söyledi sana bunu?"* dedin Türkçe — içgüdüsel, düşünmeden.

Voss'un gözleri kırpıştı. HYDRA'nın onu kim yaptığı kadar, onu kim *bulmak için* yaptığı bu anda yüzüne vurdu.

*"Senin dosyan vardı,"* dedi, sesi kırık ama net. *"Yıllarca taşıdım. Seni bulmak için kullandılar beni. Ama ben... seni uyarmak istedim."*

Natasha interkomdan: *"Blackwood. Durum?"*

*"Kontrol altında,"* dedin. Gözlerini Voss'tan ayırmadan."""
                } else if (isAttack) {
                    """Diyalog yoktu. Voss'un üzerine atladın.

Dövüş, beklendiğinden farklıydı — Voss savaşmıyordu tam olarak. Saldırılarını savuşturuyor ama karşılık vermiyordu. Elini boğazına getirdiğinde gözlerini kapattı.

*"Beni öldürme,"* dedi, sessizce. *"Söylemem gereken bir şey var."*

Elini çekttin.

Steve geride durmuş izliyordu. *"Ne oldu?"*

*"Bilmiyorum,"* dedin. Doğruydu ve yalancı hissettirdi aynı anda."""
                } else {
                    """Beyaz Göz açıldı.

Voss'un zihnine dokunduğunda ilk hissettiğin şey acıydı — kendi değil, onun. Katmanlar halinde, yıllarca birikmiş, bir insanın kimliğinin üstüne yapıştırılmış bir şey.

Ve altında, o katmanların altında —

Senin adın. Senin koordinatların. Yıllarca taşınmış, aranmış, bulunamamış.

Beyaz Göz'ü kapattın. Ellerin titriyordu.

*"Seni bulmak için mi kullandılar?"* diye sordun.

*"Evet,"* dedi Voss. *"Ama ben... bırakmak istedim."*"""
                }

                vossResp + """

---

Operasyon sonrası Voss Tower'a getirildi. Sorgu odasına alındı.

Steve sana baktı: *"Onunla konuşmak ister misin? İstemiyor musun söyle, başkası girer."*

---

🔀 Elias Voss'u sorgulamak ister misin?

1️⃣ Evet, ben gireceğim — onunla konuşmam gerekiyor.
2️⃣ Hayır, Natasha girsin — duygusal mesafeyi koru.
3️⃣ Wanda girsin — zihinsel tarama daha hızlı ve kesin olur."""
            }

            27 -> {
                val isEnter = choiceIs(lastUserMsg, 1, "ben", "gireceğim", "konuşmam", "evet ben")
                val isNatasha = choiceIs(lastUserMsg, 2, "Natasha", "mesafe", "o girsin", "Natasha girsin")
                val isWanda = choiceIs(lastUserMsg, 3, "Wanda", "zihinsel", "tarama", "Wanda girsin")
                progress = if (isEnter) progress.copy(steveTrust = progress.steveTrust + 1)
                           else if (isNatasha) progress.copy(natashaBond = (progress.natashaBond ?: 0) + 1)
                           else progress.copy(wandaBond = progress.wandaBond + 1)
                storyProgressDao.insertOrUpdate(progress)

                val sorgulama = if (isEnter) {
                    """Sorgu odasına girdiğinde Voss masanın karşısında oturuyordu, bilekleri bağlı ama gözleri açık.

*"Bekledim,"* dedi.

*"Kim seni programladı?"* dedin oturarak.

*"Programlama doğru kelime değil."* Gözleri yere indi. *"Şartlandırma. On altı yılda, adım adım. Ve senin imzan — Beyaz Göz'ün frekansı — benim için bir pusula gibiydi. Nereye gidersen oraya çekildim."*

*"İstemeden mi?"*

Uzun bir sessizlik. *"Başta istemeden. Sonra..."* Duraksadı. *"Sonra seni bulunca uyarmak istedim. İkimiz de aynı şeyiz Blackwood. Sadece farklı ellerde."*"""
                } else if (isNatasha) {
                    """Natasha sorguya girdi. Sen dışarıdan cam arkasında izledin.

Natasha, Natasha olduğu için, kırk dakikada Voss'un söylemediği şeylerin çerçevesini çizdi. Söylediklerini değil, söylemediklerini dinledi.

Çıkarken sana döndü: *"Seni arıyordu. Ama kendi iradesiyle değil — en azından başlangıçta. Bir noktada karar değiştirdi. Neden değiştirdiğini bilmiyorum."* Durakladı. *"Belki sen biliyorsundur."*"""
                } else {
                    """Wanda sorguya girdi. Kısa sürdü.

Dışarı çıktığında yüzü solgundu.

*"Ne gördün?"* diye sordun.

*"Yıllar,"* dedi Wanda, sesi alçak. *"Acı. Ve en altta — senin adın. Bir fener gibi taşımış. Seni bulmak için değil,"* diye ekledi, gözlerini sana çevirerek. *"Seni uyarmak için."*"""
                }

                sorgulama + """

---

O gece Tower sessizdi.

Voss hücresinde tutuluyordu ama tehdit değil, tanık olarak. Bu ayrım önemliydi.

Sen ise otel odasının — artık odanın, senin odanın — penceresinde oturmuştun. Elias Voss'un sözleri hâlâ kafanda dönüyordu.

*"İkimiz de aynı şeyiz. Sadece farklı ellerde."*

---

🔀 Voss'un bu sözü hakkında ne düşünüyorsun?

1️⃣ Katılıyorsun — ama bu seni korkutuyor, çünkü onun geleceği senin geleceğin olabilirdi.
2️⃣ Katılmıyorsun — sen seçimlerini kendin yaptın, o yapmadı. Fark bu.
3️⃣ Ne katılıyorsun ne de reddediyorsun — sadece dinliyorsun, henüz karar yok."""
            }

            28 -> {
                val isAgree = choiceIs(lastUserMsg, 1, "katılıyorum", "korkutuyor", "olabilirdi", "aynı")
                val isDisagree = choiceIs(lastUserMsg, 2, "katılmıyorum", "seçimlerimi", "fark bu", "farklı")
                progress = if (isAgree) progress.copy(mysteryFactor = progress.mysteryFactor + 1)
                           else if (isDisagree) progress.copy(steveTrust = progress.steveTrust + 1)
                           else progress
                storyProgressDao.insertOrUpdate(progress)

                val thinkText = if (isAgree) {
                    """İçinde dürüst bir kabul vardı: *evet*.

Farklı bir dönemde, farklı bir elde yakalanmış olsaydın — sen de Voss olabilirdin. Bu düşünce soğuk geldi, ama yalan değildi.

Wanda'nın söylediklerini hatırladın: *"Beni bulmak için değil, uyarmak için."*

Voss, o zırhın içinde dahi bir şeyleri korumuştu. Belki sen de böyle bir şeyi koruyordun — sadece adını bilmiyordun henüz."""
                } else if (isDisagree) {
                    """Hayır.

Benzer başlangıçlar benzer sonuçlar yaratmak zorunda değildi. Sen de yıllarca kovalanmıştın. Sen de sıkıştırılmıştın. Ama kaçmıştın — kendi kararlarınla, kendi hızınla.

Voss'un seçimleri onundu. Acısı gerçekti. Ama onun yolu senin yolun değildi.

Bu fark küçük görünürdü. Ama her şeydi."""
                } else {
                    """Karar vermeden dinlemek de bir seçimdi.

Belki de en dürüst olanı.

Voss'un sözleri gerçeğin bir parçasına dokunmuştu. Ama gerçeğin tamamı değildi. Ve tamamını bilmeden hüküm vermek — yirmi yıl boyunca seni şekillendiren aceleci yargıların aynısıydı.

Bu sefer bekleyecektin."""
                }

                thinkText + """

---

📖 BÖLÜM 5 SONU — KIRMIZI BUZ

Aiden Blackwood Elias Voss ile yüzleşti.
Geçmişin bir yansımasını gördü — ve kendi seçimlerinin ağırlığını hissetti.
Sovyet dosyası hâlâ çözülmeyi bekliyordu.

Tebrikler! Bölüm 5'i başarıyla tamamladın."""
            }

            // ═══════════════════════════════════════════════════════════════
            // BÖLÜM 6: KIRIK AYNA
            // ═══════════════════════════════════════════════════════════════
            29 -> {
                progress = progress.copy(chapterNumber = 6)
                storyProgressDao.insertOrUpdate(progress)
                val b6Text = loadAssetText("Bolum6_KirikAyna.md")
                    ?: "# 📖 BÖLÜM 6: KIRIK AYNA\n\nKırmızı Koruyucu'nun gerçek adı Elias Voss'tu."

                b6Text + """

---

🔀 Wanda "Seni bulmak için" dediğinde nasıl tepki veriyorsun?

1️⃣ Sakin kal, sadece sor: "Kim? Kim arıyor beni?"
2️⃣ Dışarı çık, yalnız kal — bu bilgiyi sindirmek için zamana ihtiyacın var.
3️⃣ Ekibi topla — bunu herkesin duyması gerekiyor."""
            }

            30 -> {
                val isAsk = choiceIs(lastUserMsg, 1, "sor", "kim", "sakin", "soru")
                val isLeave = choiceIs(lastUserMsg, 2, "dışarı", "yalnız", "zaman", "sindir")
                val isGather = choiceIs(lastUserMsg, 3, "ekibi topla", "herkes", "duymalı", "toplantı")
                progress = if (isAsk) progress.copy(steveTrust = progress.steveTrust + 1)
                           else if (isLeave) progress.copy(mysteryFactor = progress.mysteryFactor + 1)
                           else progress.copy(trustAvengers = "strong_positive")
                storyProgressDao.insertOrUpdate(progress)

                val wandaResp = if (isAsk) {
                    """*"Kim?"* dedin, sesin sakin çıktı ama bu sakinliğin altında ne olduğunu Wanda hissediyordu.

*"Bilmiyorum tam olarak,"* dedi Wanda. *"Voss'un zihnindeki imaj bulanıktı — bir örgüt, sembol değil bir yapı. Eski, köklü. HYDRA'dan önce. HYDRA'dan fazla."*

*"Hydra öncesi mi?"*

*"Hydra bir araçtı onlar için. Aiden—"* Bir adım attı. *"Bu örgüt seni yirmi yıl önce bırakmadı. Sadece bekledi."*

Oda döndü gibi hissettirdi bir saniye. Sonra sabitlendi. İçinde bir şey — o yirmi yıllık kaçış içgüdüsü — anında tekrar uyanmak istedi."""
                } else if (isLeave) {
                    """*"Bir dakika,"* dedin, ve çıktın.

Koridorda, tek başına, soğuk duvara yaslandın. Nefes aldın — derin, kasıtlı, kendini toplamak için öğrenilmiş bir nefes.

Yirmi yıldır bilinenden kaçtın. Ama bu — bilinmeyenden kaçmak — farklıydı.

Beş dakika sonra içeri döndün. *"Anlat,"* dedin. *"Tamamını."*

Wanda bekliyordu. Sanki biliyordu geri döneceğini."""
                } else {
                    """*"Herkesi topla,"* dedin. *"Steve, Natasha, Fury. Şimdi."*

Wanda bir an duraksadı, sonra başını salladı.

Toplantı odasında herkes olduğunda Wanda anlattı. Hepsi dinledi. Sessizlik, konuşmadan daha ağırdı.

Steve masaya eğildi: *"Bu senin sorunun değil artık. Bizim sorunumuz."*

İlk kez bu cümleyi duyduğunda içinde ne hissetttiğini tam tanımlayamadın. Ama hafif geldi. İyi anlamda hafif."""
                }

                wandaResp + """

---

Fury brifingde söyledi: Sovyet dosyası çözülmüştü.

İçinde tek bir kelime vardı. Bir isim. Türkçe değil, Rusça değil — eski bir dil, belki Latince kökten. Ve yanında bir koordinat: İstanbul, 1987.

Senin doğum yılın. Senin şehrin.

Steve sana döndü: *"İstanbul'a gitmek ister misin? Gönüllü, zorunlu değil."*

---

🔀 İstanbul operasyonuna nasıl yaklaşacaksın?

1️⃣ Evet, ben liderlik ederim — bu benim hikayem.
2️⃣ Evet, ama sadece destek olarak — duygu bulanıklığı yaratabilir.
3️⃣ Hayır, ben gidemem — çok kişisel, objektif kalamam."""
            }

            31 -> {
                val isLead = choiceIs(lastUserMsg, 1, "liderlik", "ben", "hikayem", "evet lider")
                val isSupport = choiceIs(lastUserMsg, 2, "destek", "sadece destek", "arka planda", "yardım")
                val isNo = choiceIs(lastUserMsg, 3, "hayır", "gidemem", "kişisel", "objektif")
                progress = if (isLead) progress.copy(steveTrust = progress.steveTrust + 2, mysteryFactor = progress.mysteryFactor + 1)
                           else if (isSupport) progress.copy(natashaBond = (progress.natashaBond ?: 0) + 2)
                           else progress.copy(wandaBond = progress.wandaBond + 2)
                storyProgressDao.insertOrUpdate(progress)

                val istanbulText = if (isLead) {
                    """*"Ben liderlik ederim,"* dedin. Sesin o kadar kararlı çıktı ki Steve bile bir an duraksadı.

*"Bu benim hikayem. Başından beri. Bunu başkasına bırakmak—"* Durdun. *"Olmaz."*

Natasha başını eğdi — saygıyla. *"Tamam. Ama operasyonun duygusal boyutu seni etkiler. Bunu bilerek git."*

*"Biliyorum,"* dedin. *"Bilerek gidiyorum."*"""
                } else if (isSupport) {
                    """*"Giderim,"* dedin, *"ama liderlik etmem. Çok kişisel. Karar anlarında bulanıklaşabilirim."*

Bu, kolay söylenen bir şey değildi. Sınırını bilmek ve onu söylemek — yirmi yıl önce öğrenmediğin bir şeydi.

Steve başını salladı: *"Akıllıca. Natasha liderlik eder, sen destek."*

Natasha sana baktı. Gözlerinde bir şey vardı — onay mıydı, saygı mıydı, bilmiyordun. Ama sıcaktı."""
                } else {
                    """*"Gidemem,"* dedin. *"Bu benim hikayem ama... tam da bu yüzden. Objektif kalamam. Birini tehlikeye atabilirim."*

Sessizlik.

Steve: *"Emin misin?"*

*"Evet."*

Wanda yanına geldi, alçak sesle: *"Gitmemek de bir seçim. Ve bazen en zor olanı bu."*

Ekip İstanbul'a gitti. Sen Tower'da kaldın. Voss'un hücresinin önünde beklediğini fark ettiğinde, içindeki cevabı aslında zaten bulmuştun."""
                }

                istanbulText + """

---

İstanbul'daki koordinat: tarihi bir konak, bodrumunda on yıllarca dokunulmamış bir arşiv.

Arşivde bulduklarını Stark şifreli bağlantıdan iletti.

Senin hakkında yazılmış raporlar. Beş yaşında başlayan. Ailenin adları. Ve en altta — bir karar notu, 1992 tarihli.

*"Denek 7-A'nın doğal gelişimi izlenmeye devam edecek. Müdahale yok. Zaman kıymetli bir araştırmacıdır."*

Sen bir denek değildin. Sen bir *proje*ydin.

---

🔀 Bu gerçeği öğrendikten sonra ilk tepkin ne?

1️⃣ Öfke — soğuk, hesaplı, yönlendirilmiş bir öfke.
2️⃣ Uyuşma — bu kadar büyük bir şeyi işlemek zaman alır.
3️⃣ Netlik — sonunda bir cevap. Korku değil, rahatlama gibi bir şey."""
            }

            32 -> {
                val isAnger = choiceIs(lastUserMsg, 1, "öfke", "öfkeli", "hesaplı", "soğuk öfke")
                val isNumb = choiceIs(lastUserMsg, 2, "uyuşma", "işlemek", "zaman", "dondum")
                val isClarity = choiceIs(lastUserMsg, 3, "netlik", "cevap", "rahatlama", "sonunda")
                progress = if (isAnger) progress.copy(mysteryFactor = progress.mysteryFactor + 2)
                           else if (isNumb) progress.copy(flightInstinct = progress.flightInstinct + 1)
                           else progress.copy(steveTrust = progress.steveTrust + 2, trustAvengers = "strong_positive")
                storyProgressDao.insertOrUpdate(progress)

                val finalText = if (isAnger) {
                    """Öfke geldi. Ama alışık olduğun türden değil — patlayıcı, dağıtıcı değil.

Soğuk. Hesaplı. Bir hedefi olan öfke.

Yirmi yıl boyunca neden kaçtığını biliyordun artık. Ve bu bilmek, öfkeyi bir silaha dönüştürdü.

Steve kapıya geldi, seni izledi. Bir şey söylemedi. Ama yanında durdu."""
                } else if (isNumb) {
                    """Hiçbir şey hissetmedin.

Bu, panikten daha korkutucuydu.

Natasha geç saatte yanına geldi, sessizce. Kahve koydu masana, içip içmeyeceğini sormadan.

*"Zaman alır,"* dedi. *"Büyük şeyler böyle işlenir. Hemen değil — katman katman."*

Kahveyi tutunca ellerin titrediğini fark ettin."""
                } else {
                    """Paradoks gibiydi ama doğruydu: rahatlama.

Yirmi yıl boyunca neyin içinde olduğunu bilmeden kaçmıştın. Şimdi biliyordun. Ve bilmek — ne kadar ağır olursa olsun — bilinmezlikten hafifti.

Wanda odasına geldi: *"İyi misin?"*

*"Hayır,"* dedin. *"Ama ilk kez ne olduğunu biliyorum. Bu fark ediyor."*"""
                }

                finalText + """

---

O gece ekip toplandı — bu sefer Fury çağırmadan, kendi isteğiyle.

Steve: *"Bundan sonra ne istiyorsun Blackwood?"*

İlk kez bu soruyu soran kişi sen değildin. Ve ilk kez cevabını biliyordun.

---

🔀 "Bundan sonra ne istiyorsun?" sorusuna cevabın ne?

1️⃣ "Onları bulmak istiyorum. Ve bitirmek."
2️⃣ "Bilmiyorum henüz. Ama burada kalmak istiyorum."
3️⃣ "Voss'u kurtarmak istiyorum. Sonra bakarız."""
            }

            33 -> {
                val isHunt = choiceIs(lastUserMsg, 1, "bulmak", "bitirmek", "onları", "avlamak")
                val isStay = choiceIs(lastUserMsg, 2, "kalmak", "burada", "bilmiyorum", "henüz")
                val isVoss = choiceIs(lastUserMsg, 3, "Voss", "kurtarmak", "önce Voss")
                progress = if (isHunt) progress.copy(mysteryFactor = progress.mysteryFactor + 2, trustAvengers = "strong_positive")
                           else if (isStay) progress.copy(steveTrust = progress.steveTrust + 3, trustAvengers = "strong_positive")
                           else progress.copy(wandaBond = progress.wandaBond + 2, natashaBond = (progress.natashaBond ?: 0) + 1)
                storyProgressDao.insertOrUpdate(progress)

                val endText = if (isHunt) {
                    """*"Onları bulmak istiyorum,"* dedin. *"Ve bitirmek."*

Sessizlik. Ama farklı bir sessizlik — öncekiler belirsizlikti. Bu, karar.

Steve masaya eğildi. *"Tamam. Bunu birlikte yaparız."*

Sam Wilson: *"İşte bu. Hoş geldin Blackwood — gerçekten bu sefer."*

Natasha sana baktı, uzun. Sonra başını salladı.

Wanda gülümsedi — kırılgan ama gerçek."""
                } else if (isStay) {
                    """*"Bilmiyorum henüz,"* dedin dürüstçe. *"Ama burada kalmak istiyorum. Bunu biliyorum."*

Bu, büyük bir cümleydi. Yirmi yıl için büyük.

Steve ayağa kalktı, elini uzattı. Tokalaşma değil — bir tür yenileme.

*"Yeter bu."*

Elini uzattın. Ve ilk kez yirmi yıldır, elini tutan birinin elini geri bırakmak istemedın."""
                } else {
                    """*"Voss'u kurtarmak istiyorum,"* dedin. *"O da bizim gibi biri. Sadece daha az şanslı."*

Wanda'nın gözleri doldu — bunu belli etmedi ama sen fark ettin.

Steve: *"Hukuki süreç başlatılabilir. HYDRA kurbanı statüsü — kolay değil ama imkânsız da değil."*

*"Başlat,"* dedin.

Ve ilk kez, birisini kurtarmak için bir şey istiyordun. Kaçmak için değil. Bu fark, her şeydi."""
                }

                endText + """

---

📖 BÖLÜM 6 SONU — KIRIK AYNA

Aiden Blackwood gerçeği öğrendi: yirmi yıl boyunca bir proje olduğunu.
Ve bu gerçeğin ağırlığı altında ezilmek yerine, bir karar verdi.
Avengers artık görev değil — ev gibiydi.

Tebrikler! Bölüm 6'yı başarıyla tamamladın."""
            }

            34 -> {
                // Bölüm 7 Başlangıç — Toplantı Odası, Yabancı Adam
                progress = progress.copy(chapterNumber = 7)
                storyProgressDao.insertOrUpdate(progress)
                val b7Text = loadAssetText("Bolum7_KaranlıkAyna.md") ?: ""
                b7Text + """

---

Wanda çok yavaşça konuştu, ses tonu düz ama içinde bir şey titriyordu: *"O adamın zihnine dokunduktan sonra söylemem gerekiyor."*

Sessizlik.

*"Zihninde senin beş yaşındaki fotoğrafın vardı. Ve altında bir not: 'Denek 7-A aktif. Birinci Aşama tamamlandı.'"*

Oda sessizdi. Adam hâlâ ayaktaydı, dosyayı tutuyordu, sabırlıydı — sanki bu anın geleceğini yıllardır biliyormuş gibi.

Fury konuştu: *"Adı Dr. Marcus Hale. Eski Kör Nokta teorisyeni — örgütün bilişsel silahlar kolunun kurucusu. İki ay önce bize teslim olmak istediğini söyledi. Karşılığında tek şart istedi: Seninle yüz yüze konuşmak."*

Steve sana baktı. Karar senindi.

---

🔀 Dr. Hale'e ne yapacaksın?

1️⃣ Doğrudan sor: "Benden ne istiyorsun?"
2️⃣ Odadan çık — bunu hazmetmek için zaman lazım.
3️⃣ Wanda'ya bak: önce zihnini tam oku, sonra konuş."""
            }
            35 -> {
                // Seçim 1: Hale'e tepki
                val isAsk    = choiceIs(lastUserMsg, 1, "sor", "ne istiyorsun", "direkt", "konuş")
                val isLeave  = choiceIs(lastUserMsg, 2, "çık", "dışarı", "zaman", "hazmet", "bekle")
                val isWanda  = choiceIs(lastUserMsg, 3, "Wanda", "zihin", "oku", "tara")

                progress = when {
                    isAsk   -> progress.copy(steveTrust = progress.steveTrust + 1)
                    isLeave -> progress.copy(flightInstinct = progress.flightInstinct + 1)
                    else    -> progress.copy(wandaBond = progress.wandaBond + 1)
                }
                storyProgressDao.insertOrUpdate(progress)

                val responseIntro = when {
                    isAsk -> """Masanın üzerinden adama baktın. Sesin sakin, keskin: *"Benden ne istiyorsun?"*

Hale dosyayı masaya koydu, itiydi — bir silah değil, teslim edilen bir şey gibi. *"Seni durdurmak için değil,"* dedi. *"Seni tamamlamak için geldim."*

*"'Tamamlamak',"* tekrarladın. Kelime ağzında yanlış hissettirdi.

*"Denek 7-A programı bitmedi Blackwood. Sen bitirdin — kaçarak. Ama protokol hâlâ aktif. Biri seni bulup tamamlamak isteyecek. Ben önce geldim çünkü ben... pişmanım."*"""
                    isLeave -> """Ayağa kalktın ve kapıya yürüdün. Kimse durdurmadı.

Koridorda tek başına duruyordun, fotoğrafın görüntüsü zihninde yanıyor: beş yaşında, bir deney odasında, ne olduğunu bilmeden. O çocuk sendin. Ve birisi onu yıllarca dosyasında taşımıştı.

Üç dakika sonra geri döndün. Kapıyı açtın, adam hâlâ aynı yerde duruyordu — bekliyordu.

*"Tamam,"* dedin. *"Konuş."*"""
                    else -> """Gözlerinle Wanda'ya işaret ettin. O da anladı.

Hale'in yanına yaklaştı. Adam direnmedi — zaten direnmeyeceğini biliyordu ya da umursamıyordu. Wanda parmaklarını şakağına götürdü, gözleri kızıla döndü.

Otuz saniye. Yavaş bir nefes. Sonra Wanda geri çekildi, yüzü solgundu.

*"Gerçekten pişman,"* dedi sessizce. *"Ve korkuyor — senden değil. Başkalarından. Seni bulmaya çalışacak olan birilerinden."*"""
                }

                responseIntro + """

---

Hale masaya oturdu. Dosyayı açtı.

*"Kör Nokta programı, sizi — Beyaz Göz taşıyıcıları — bulup aktive etmek için kuruldu. Yedi yaşında tespit edildiniz. Aileni ikna ettiler — resmi bir 'burs' programıydı görünürde."*

*"Ailemi,"* dedin.

*"Annenin imzası var burada. Babanın da. İkisi de sizi kurtardıklarını sanıyorlardı. Program onlara çok ikna edici görünmüş olmalı."*

Ellerin masanın altında bir yumruk yaptı. Natasha bunu gördü — bir şey söylemedi, sadece baktı.

*"Ve 'tamamlamak' ne demek?"* diye sordun.

*"İkinci Aşama,"* dedi Hale. *"Beyaz Göz'ün tam potansiyeli kilitli. Sizi aktive etmek — tam aktive etmek — Kör Nokta'ya yeterince güçlü bir teorik silah verecekti. Ben o teorisi yazdım. Otuz yıl önce. O zaman... bunun ne olduğunu tam anlamıyla bilmiyordum."*

---

🔀 Hale'in "pişmanım" sözüne nasıl tepki veriyorsun?

1️⃣ Soğuk ve sert: "Pişmanlık yetmez. Ne istediklerini anlat."
2️⃣ Beklenmedik bir şey sor: "Annem ve babam hâlâ hayatta mı?"
3️⃣ Ayağa kalk ve çık — bu kadar bilgi yeterli, gerisini istemiyorsun."""
            }
            36 -> {
                // Seçim 2: Hale'in pişmanlığına tepki
                val isCold    = choiceIs(lastUserMsg, 1, "soğuk", "sert", "yetmez", "ne istediklerini", "anlat")
                val isParents = choiceIs(lastUserMsg, 2, "annem", "babam", "ebeveyn", "aile", "hayatta mı")
                val isLeave   = choiceIs(lastUserMsg, 3, "çık", "yeterli", "istemiyorum", "dur", "kapat")

                progress = when {
                    isCold    -> progress.copy(mysteryFactor = progress.mysteryFactor + 1, steveTrust = progress.steveTrust + 1)
                    isParents -> progress.copy(natashaBond = progress.natashaBond + 1, steveBond = progress.steveBond + 1)
                    else      -> progress.copy(flightInstinct = progress.flightInstinct + 2)
                }
                storyProgressDao.insertOrUpdate(progress)

                val response = when {
                    isCold -> """Sesin hiç titremedi. *"Pişmanlık yetmez. Ne istediklerini anlat — tam olarak."*

Hale'in çenesi gerildi. *"İkinci Aşama, Beyaz Göz'ün 'Kırmızı Geçiş' olarak adlandırdıklarını tetiklemeyi hedefliyordu. Aktive edilmiş bir taşıyıcı, sınırlı alanda gerçekliği yeniden yazabilir — hafıza, algı, nedensellik. Kendi isteğiyle değil. Tetikleyici bir frekanssla."*

*"Bir uzaktan kumanda,"* dedin.

*"Evet. Tam olarak."*

Natasha masaya eğildi: *"Bu frekans şu an kimin elinde?"*"""
                    isParents -> """Sesin beklenmedik çıktı — sert değil, sadece ham: *"Annem ve babam hâlâ hayatta mı?"*

Hale duraksadı. İlk kez duraksadı — ilk kez gerçekten insan gibi bir şey yaptı.

*"Hayatta,"* dedi. *"İzole tutuluyorlar. Gönüllü değil. Kör Nokta, sizi bulmak için bir koz olarak..."*

Odada kimse konuşmadı. Steve'in yüzü gerildi. Sam masaya yumruğunu yavaşça koydu.

Natasha ayağa kalktı: *"Nerede?"*"""
                    else -> """Ayağa kalktın, sandalyeyi geri ittirdin. *"Bu kadar yeterli."*

Hale sesi yükseltmedi. *"Blackwood. Kör Nokta senin konumunu biliyor. Buraya gelmelerini en fazla altı günde bekliyorum."*

Duraksadın ama dönmedin.

Steve arkandan konuştu: *"Hazır olduğunda dinleriz. Baskı yok."*

Kalan sohbeti Fury Steve ve Natasha yaptı. Sen odanın köşesinde, pencereye bakarak kaldın. Wanda yanına geldi, bir şey söylemedi — sadece oturdu ve sessizliği paylaştı."""
                }

                response + """

---

Toplantı iki saat daha sürdü. Hale her şeyi anlattı: Kör Nokta'nın ağ yapısını, İkinci Aşama'nın teknik detaylarını, tetikleyici frekansın nerede saklandığını, kimlerin bu bilgiye sahip olduğunu.

Ve en son, masanın üzerine küçük bir metal kutu koydu.

*"Bu, aktivasyon protokolünü iptal edebilecek tek şey,"* dedi. *"Tersine mühendislik — kendi çalışmam. Yirmi yıl sürdü. Sen hayatta kaldığın için... zaman vardı."*

Kutuyu açtı. İçinde küçük, kristal bir cihaz vardı — mavi parıltılı, tanıdık bir frekansta titreşen.

Fury: *"Bu cihazın nasıl kullanılacağı bir sorun. Kör Nokta'nın merkezi tesisine girmen gerekiyor. Ve o tesis..."*

Steve devam etti: *"İstanbul'un altında. Yirmi metre derinlikte. Tam güvenlik."*

---

🔀 Cihaz hakkında ne düşünüyorsun?

1️⃣ "Ben girerim. Tek başıma."
2️⃣ "Ekiple gideriz — plan yapalım."
3️⃣ "Önce annem ve babam. Önce onları kurtarın." (sadece isParents seçtiysen bu seçenek anlamlı)"""
            }
            37 -> {
                // Seçim 3: Cihaz & operasyon kararı
                val isSolo = choiceIs(lastUserMsg, 1, "tek başıma", "yalnız", "ben girerim", "solo")
                val isTeam = choiceIs(lastUserMsg, 2, "ekip", "birlikte", "plan", "ekiple")
                val isFirst = choiceIs(lastUserMsg, 3, "önce", "aile", "annem", "babam", "kurtarın")

                progress = when {
                    isSolo  -> progress.copy(mysteryFactor = progress.mysteryFactor + 2, flightInstinct = progress.flightInstinct + 1)
                    isTeam  -> progress.copy(steveTrust = progress.steveTrust + 2, trustAvengers = "strong_positive")
                    else    -> progress.copy(natashaBond = progress.natashaBond + 2, wandaBond = progress.wandaBond + 1, commitmentLevel = "family_first")
                }
                storyProgressDao.insertOrUpdate(progress)

                val response = when {
                    isSolo -> """*"Ben girerim,"* dedin. *"Tek başıma."*

Odada bir nefes tutuldu — birden fazla nefes, aynı anda.

Steve: *"Bu intihar."*

*"Hayır,"* dedin. *"Kör Nokta, Beyaz Göz'ü aktif görmek istiyor. Beni görmek istiyor. Beni bir gösteri olarak kullanmak istiyorlar. Bunu kullanabilirim. Bir ekip varsa, operasyon oluyor. Ben yalnızsam, tuzak kuruyor gibi görünürüm."*

Natasha düşünceli baktı. *"Bu... aslında mantıklı."*

*"Teşekkür ederim,"* dedin kuru bir tonla.

*"Övgü değildi."*"""
                    isTeam -> """*"Ekiple gideriz,"* dedin. *"Plan yapalım."*

Steve'in omuzlarından bir şey düştü — görünmez bir ağırlık, görünmez bir endişe.

*"Tamam,"* dedi. *"Böyle yapıyoruz."*

Masa etrafında toparlandınız. Fury haritaları açtı. Natasha çıkış rotalarını işaretledi. Sam hava desteğini hesapladı. Wanda zihinsel tarama perimetrelerini çizdi.

Ve sen ilk kez — gerçek anlamda ilk kez — bir masanın etrafında, seni bekleyen insanlarla, onlardan biri gibi oturdun."""
                    else -> """*"Önce annem ve babam,"* dedin. *"Önce onları kurtarın."*

Natasha hemen: *"Konum?"*

Hale dosyadan bir sayfa çıkardı. *"Prag. Bir S.H.I.E.L.D. kapı kuruluşunun arkasında, Kör Nokta bağlantısı olan özel bir tesis."*

Fury: *"İki paralel operasyon. Romanoff — Prag. Rogers — İstanbul hazırlık."*

Steve sana baktı. *"Haklısın. Seni bu programa sokanlar önce hesap verecek."*

İlk kez, onların seni duymak için gerçekten dinlediğini hissettin."""
                }

                response + """

---

Toplantı dağıldı. Fury Hale'i güvenli bir odaya götürdü. Plan yapılmaya başlandı.

Sen asansörde Wanda ile yalnız kaldın. O konuşmak için bekledi — biliyordun bunu, Wanda her zaman beklerdi.

*"Zihninde ne gördüm biliyor musun?"* dedi sonunda.

*"Hale'in zihninde mi?"*

*"Hayır. Seninkinde. Toplantı boyunca."*

Duraksadın.

*"Korku değildi,"* dedi Wanda. *"İnsanlar genelde korku dolu olur böyle anlarda. Sen... meraktaydın. Hâlâ meraktaydın."*

Asansör kapısı açıldı.

---

🔀 Wanda'ya ne cevap veriyorsun?

1️⃣ "Merakı bir lüks sayıyordum. Belki yanılıyormuşum."
2️⃣ Hiçbir şey söyleme, sadece çık asansörden.
3️⃣ "Sen ne hissediyordun? Benim zihnime girerken.""""
            }
            38 -> {
                // Seçim 4: Wanda ile asansör
                val isShare  = choiceIs(lastUserMsg, 1, "merak", "lüks", "yanılıyormuşum", "söyle")
                val isSilent = choiceIs(lastUserMsg, 2, "hiçbir şey", "çık", "sessiz", "geç")
                val isAskW   = choiceIs(lastUserMsg, 3, "sen", "hissediyordun", "girerken", "sordun")

                progress = when {
                    isShare -> progress.copy(wandaBond = progress.wandaBond + 2)
                    isSilent -> progress.copy(mysteryFactor = progress.mysteryFactor + 1)
                    else    -> progress.copy(wandaBond = progress.wandaBond + 3, natashaBond = progress.natashaBond + 1)
                }
                storyProgressDao.insertOrUpdate(progress)

                val wandaResponse = when {
                    isShare -> """*"Merakı bir lüks sayıyordum,"* dedin. *"Yirmi yıldır. Merak etmek, bir yerde kalmayı gerektiriyor. Ben hep gidecektim."*

Wanda sana baktı — o bakış, her şeyi görmeye alışmış ama yine de şaşırabilen türden.

*"Ve şimdi?"* diye sordu.

Koridorda bir an durdun. *"Şimdi... belki gitmemeye çalışıyorum."*

Wanda gülümsedi. Küçük, gerçek, kırılgan. *"Bu yeterli,"* dedi."""
                    isSilent -> """Asansörden çıktın, bir şey söylemeden.

Wanda da bir şey eklemedi. Bu, onun en güzel yanlarından biriydi — konuşmaya zorlamazdı.

Koridorun sonunda Natasha duruyordu, seni bekliyordu. Hiçbir şey sormadan yanına yaklaştı ve omuz omuza yürüdünüz.

Bazı şeyler kelime gerektirmiyordu."""
                    else -> """*"Sen ne hissediyordun?"* diye sordun. *"Benim zihnime girerken."*

Wanda durdu. Beklemediğin bir soruydu bu — kendisi için bile.

*"Genişlik,"* dedi sonunda. *"İnsanların zihinleri genellikle dardır. Senin zihnin... çok yer kaplıyor. Sanki içinde onlarca yıl birikmiş bir şey var, hâlâ açılmamış."*

*"Açılmamış mı?"*

*"Açılmayı bekleyen."* Durdu. *"Seni korkuttu mu bu?"*

*"Hayır,"* dedin. Doğruydu. *"Merak ettirdi."*"""
                }

                wandaResponse + """

---

Geceyi Tower'da geçirdin — odanda değil, çatıda. Alışkanlıktı bu: kapalı mekânlar, sınırlı çıkışlar. Eski refleksler çok kolay geçmiyordu.

Natasha saat üçte geldi. Yanına oturdu, bacaklarını uzattı, New York ışıklarına baktı. Bir şey sormadı.

*"Uyuyamadın mı?"* dedin sonunda.

*"Uyuyamıyorum hiç operasyon öncesinde,"* dedi. *"Alışkın değilim buna dememeliyim — alıştım aslında. Sadece faydalı bulmuyorum."*

Bir süre sessiz kaldınız.

*"Ailenle ilgili kısımda,"* dedi Natasha, *"yüzünde bir şey gördüm."*

*"Ne?"*

*"İlk kez kaybolmayı düşünmediğini."*

---

🔀 Natasha'ya ne diyorsun?

1️⃣ "Haklısın. Artık düşünmüyorum."
2️⃣ "Düşünüyorum. Ama bu sefer gitmek istemiyorum."
3️⃣ Hiçbir şey söyleme — sadece otur ve New York'a bak."""
            }
            39 -> {
                // Seçim 5: Çatı — Natasha ile gece
                val isConfirm = choiceIs(lastUserMsg, 1, "haklısın", "artık düşünmüyorum", "kalmak", "gitmiyorum")
                val isHonest  = choiceIs(lastUserMsg, 2, "düşünüyorum", "gitmek istemiyorum", "ama", "dürüst")
                val isSilence = choiceIs(lastUserMsg, 3, "hiçbir şey", "sessiz", "otur", "bak")

                progress = when {
                    isConfirm -> progress.copy(natashaBond = progress.natashaBond + 2, steveTrust = progress.steveTrust + 1)
                    isHonest  -> progress.copy(natashaBond = progress.natashaBond + 3, trustAvengers = "strong_positive")
                    else      -> progress.copy(natashaBond = progress.natashaBond + 1, mysteryFactor = progress.mysteryFactor + 1)
                }
                storyProgressDao.insertOrUpdate(progress)

                val natResponse = when {
                    isConfirm -> """*"Haklısın,"* dedin. *"Artık düşünmüyorum."*

Natasha bir şey söylemedi. Ama omzu hafifçe senin omunla temas etti — bilinçli, kasıtlı.

*"İyi,"* dedi sonunda, tek kelime, ama içinde bir sürü anlam taşıyan türden.

Saat dörde kadar konuşmadınız. Ama gitmediniz de."""
                    isHonest -> """*"Düşünüyorum,"* dedin. *"Refleks. Yirmi yıl. Ama bu sefer... gitmek istemiyorum."*

Natasha sana döndü. Tam döndü, ilk kez doğrudan baktı o gece.

*"Bu fark,"* dedi, *"her şeydir."*

Sesi garip bir şekilde sesinin genel tonundan farklıydı — daha yumuşak, daha az hesaplı. Sadece o an için açılmış bir şeydi.

*"Teşekkür ederim,"* dedin, neyi kastettiğini tam olarak bilmeden.

*"Ne için?"*

*"Beklemek için."*"""
                    else -> """Bir şey söylemedin. Sadece oturdun, omzun ona değdi ve New York'a baktınız.

Natasha da konuşmadı. Bunun iyi bir şey olduğunu anlıyordunuz ikiniz de — kelime gerektirmeyen bir yer, kelime gerektirmeyen bir zaman.

Sabahın altısında güneş doğdu. Natasha kalktı, ceketini düzeltti.

*"Sabah brifingi var,"* dedi, ve gitti.

Sen bir süre daha kaldın."""
                }

                natResponse + """

---

Sabah brifingi kısaydı ve acımasız: İstanbul operasyonu kırk sekiz saat içinde. Hale'in verdiği koordinatlar doğrulandı. Kör Nokta'nın iki tesisi tespit edildi — biri sahte, biri gerçek. Gerçek olan, yüzde seksen olasılıkla güçlü bir psionik bariyer taşıyordu.

Wanda: *"Girenin zihnine müdahale edebilirler. Seni kendi kontrollerine sokmak isteyebilirler."*

*"Deneyebilirler,"* dedin.

*"Bu ciddiye alınması gereken bir risk,"* dedi Steve.

*"Biliyorum."* Durdun. *"Ama Beyaz Göz onların frekansıyla çalışmıyor. Benim frekansım farklı. Girişimde bulunan... hasar görür."*

Fury not aldı. *"Teorik."*

*"Her şey teorik,"* dedin, *"ta ki değil olana kadar."*

---

🔀 Operasyon planında ne rolü üstleneceksin?

1️⃣ "Birincil saldırı — cihazı ben takacağım."
2️⃣ "Keşif — önce içeriyi göreyim, sonra karar."
3️⃣ "Tuzak ol — beni istedikleri için beni yem olarak kullanalım." """
            }
            40 -> {
                // Seçim 6: Operasyon rolü
                val isPrimary  = choiceIs(lastUserMsg, 1, "birincil", "saldırı", "ben takacağım", "cihaz")
                val isScout    = choiceIs(lastUserMsg, 2, "keşif", "önce göreyim", "izle", "tara")
                val isBait     = choiceIs(lastUserMsg, 3, "tuzak", "yem", "kullan", "beni kullanın")

                progress = when {
                    isPrimary -> progress.copy(steveBond = progress.steveBond + 2, commitmentLevel = "all_in")
                    isScout   -> progress.copy(mysteryFactor = progress.mysteryFactor + 1, natashaBond = progress.natashaBond + 1)
                    else      -> progress.copy(steveTrust = progress.steveTrust + 2, samRapport = progress.samRapport + 2, commitmentLevel = "sacrifice_willing")
                }
                storyProgressDao.insertOrUpdate(progress)

                val opResponse = when {
                    isPrimary -> """*"Birincil saldırı,"* dedin. *"Cihazı ben takacağım."*

Steve sana baktı, uzun. *"Emin misin?"*

*"Programı kim yarattıysa, ben de bu programın panzehirini taşıyacağım,"* dedin. *"Bu benim işim."*

Sam Wilson: *"Sırtın kollanıyor. Vaat."*

Natasha haritaya eğildi. *"Giriş rotası var — güneydoğu tüneli. Güvenlik kör noktaları burada ve burada."*

Plan şekillenmeye başladı."""
                    isScout -> """*"Önce keşif,"* dedin. *"İçeriyi göreyim, sonra karar."*

Natasha başını salladı — sana en benzeyen tepki buydu.

*"Makul,"* dedi. *"Ben de keşifle giderim. İkimiz daha az iz bırakırız."*

Steve itiraz etmedi. Güveniyordu artık — hem sana hem Natasha'ya.

Plan şekillendi: sen ve Natasha öne, ekip desteğe."""
                    else -> """*"Beni yem olarak kullanın,"* dedin.

Oda sessizleşti.

*"Beni istediklerini biliyoruz. Kör Nokta, Denek 7-A'yı aktive etmek istiyor. Ben gidersem — gözetimli, kontrolsüz gibi görünerek — ana kapıyı açarlar. Siz arkadan girersiniz."*

Sam: *"Bu... Tanrım bu çok riskli."*

*"En etkili plan da bu,"* dedi Natasha sessizce.

Steve uzun süre sana baktı. *"Bunu istemiyorum."*

*"Biliyorum,"* dedin. *"Ama ben istiyorum. Bu sefer kaçmak için değil."*"""
                }

                opResponse + """

---

Kırk sekiz saat geçti.

İstanbul operasyonu başladı.

Tesise girişte her şey plana uydu — fazla uydu. Natasha bunu tehlike işareti olarak okudu, sağ elini eğitti. Haklıydı.

İçeride seni bekleyen biri vardı.

Bir kadın, elli yaşlarında, beyaz saçlı. Tek başına, ortada duruyordu — silahsız, ellerini göstererek. *"Blackwood,"* dedi Türkçeyle başlayıp İngilizceye geçerek. *"Ben de bir taşıyıcıyım. Kırmızı Göz. Ve ben de kaçmak istiyorum."*

Beyaz Göz'ün tüm sinir uçları onu tanıdı — frekans, imza, enerji dili. Yalan söylemiyordu.

---

🔀 Bu kadına nasıl yaklaşıyorsun?

1️⃣ İnan ve yanına al — o da benim gibiyim.
2️⃣ Güvenme, ama bırakma — Wanda okusun önce.
3️⃣ Planı bozma — onu geride bırak, cihazı tak ve çık."""
            }
            41 -> {
                // Seçim 7 (SON KARAR) — Kırmızı Göz taşıyıcısı
                val isTrust   = choiceIs(lastUserMsg, 1, "inan", "yanına al", "benim gibiyim", "güven")
                val isVerify  = choiceIs(lastUserMsg, 2, "güvenme", "ama bırakma", "Wanda", "oku")
                val isLeave   = choiceIs(lastUserMsg, 3, "planı bozma", "geride bırak", "cihazı tak", "çık")

                progress = when {
                    isTrust  -> progress.copy(wandaBond = progress.wandaBond + 1, natashaBond = progress.natashaBond + 1, commitmentLevel = "compassionate")
                    isVerify -> progress.copy(steveTrust = progress.steveTrust + 1, natashaBond = progress.natashaBond + 2)
                    else     -> progress.copy(mysteryFactor = progress.mysteryFactor + 2, commitmentLevel = "mission_focused")
                }
                storyProgressDao.insertOrUpdate(progress)

                val finalChoice = when {
                    isTrust -> """Adım attın. Ona doğru. Avucunu açtın — tehdit değil, tanınma.

*"Adın ne?"* diye sordun.

*"Mira,"* dedi. Sesi titriyordu — korkudan değil, uzun bir bekleyişin sona erdiğini hissedince titreyen türden.

*"Kaç yıl?"* diye sordun.

*"Otuz dört."*

Beyaz Göz kızıl frekansa dokundu — iki güç, iki taşıyıcı, ilk kez serbest. Birbirini tanıyan iki el gibi."""
                    isVerify -> """*"Wanda,"* dedin radyodan. *"Kadını tara."*

On saniye. Yirmi. Wanda'nın sesi: *"Gerçek. Ve korkuyor — tuzak değil bu."*

Adım attın. *"Adın ne?"*

*"Mira."*

*"Natasha,"* dedin, *"onu al yanına."*

Natasha tereddüt etti — bir saniye, iki saniye — sonra ilerledi. Güven zor geçiyordu herkes için."""
                    else -> """*"Planı bozmuyorum,"* dedin, hem kadına hem radyoya. *"Mira, durun burada. Operasyon bittikten sonra dönüyorum."*

Kadının yüzünde bir şey kırıldı — umut değil, ama umuda yakın bir şey kayboldu.

Cihazı taktın. Frekans devre dışı kaldı. Kör Nokta'nın psionik bariyeri çöktü.

Ve geri döndüğünde Mira hâlâ oradaydı. Beklemişti."""
                }

                // Bölümün kapanışı — flag'lere göre özelleşen son paragraf
                val trustLevel = progress.steveTrust + progress.natashaBond + progress.wandaBond
                val flightLevel = progress.flightInstinct
                val endVariant = when {
                    trustLevel >= 12 -> """Operasyon başarılıydı. Kör Nokta'nın aktivasyon protokolü devre dışı kaldı. Mira tahliye edildi. Hale tutuklandı — gönüllü olarak.

Tower'a döndüğünüzde Steve kapıda sizi bekliyordu. Sana baktı, hiçbir şey sormadı.

*"Hoş geldin,"* dedi sadece.

İki kelime. Ama içinde yirmi yıllık bir kapının kapanma sesi vardı."""
                    flightLevel >= 4 -> """Operasyon başarılıydı. Kör Nokta'nın protokolü devre dışı kaldı.

Tower'a dönerken ellerinin hâlâ hafifçe titrerken fark ettin. Eski refleks — kaçmak, kaybolmak, başka bir şehir, başka bir isim.

Ama bu sefer asansöre bindin. Yukarı çıktın. Kapıyı açtın.

Kalmayı seçmek de bir cesaret gerektiriyordu. En az kaçmak kadar."""
                    else -> """Operasyon başarılıydı.

Cihaz yerleştiridi, frekans iptal edildi, Mira kurtarıldı.

Natasha raporunu yazarken sana tek bir mesaj attı: *"İyi iş."*

Bunun ne kadar çok anlam taşıdığını bilen sadece ikinizdì."""
                }

                finalChoice + """

---

""" + endVariant + """

---

📖 BÖLÜM 7 SONU — KARANLIK AYNA

Aiden Blackwood'un gerçek hikayesi başlıyor.
Denek 7-A kaydı silinmedi — ama artık başka ellerde değil.
Karanlık ayna kırıldı. Arkasında ne olduğunu görmek için gözler açık olmalı.

Tebrikler! Bölüm 7'yi başarıyla tamamladın."""
            }

            else -> {
                """📖 **TÜM BÖLÜMLER TAMAMLANDI**

Aiden Blackwood'un hikayesi tamamlandı. Tüm kararların, tüm bölümlerdeki seçimlerinin toplamıyla bu noktataya geldin.

Hikayeyi yeniden oynamak için bölüm listesinden herhangi bir bölümü seçebilirsin — farklı seçimlerle farklı bir Aiden yolculuğu keşfedebilirsin.

🔒 **Bölüm 8 — Yakında**"""
            }
        }
    }
}
