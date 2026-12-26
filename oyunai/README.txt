Oyun AI (Fabric 1.21.6)  -  sadece senin gördüğün oyun içi yapay zeka yardımcısı

KURULUM
1) Oyunu bir kez aç. Mod config/oyunai.txt dosyasını kendisi oluşturur (Prism > instance > Klasör > .minecraft/config).
2) Dosyayı not defteriyle aç, anahtarını doğru satıra yaz (anahtar_gemini=... gibi), kaydet.
3) Oyunda /ai yukle yaz.  Anahtarı komutla girme, komut geçmişine yazılır. Anahtarı kimseyle paylaşma.

CEVAP PANELİ (sağda)
 Cevaplar sohbete değil ekrandaki panele yazılır. Sayılar yeşil, sonuç satırları sarı.
 /ai panel konum sag-ust|sag-alt|sol-ust|sol-alt
 /ai panel x <n>  /ai panel y <n>        kenardan boşluk
 /ai panel genislik <n>  /ai panel yukseklik <n>
 /ai panel yazi <yüzde>                  yazı boyutu (115 = varsayılan, 60-300)
 /ai panel sure <sn>                     ne kadar görünsün (0 = hep)
 /ai panel dene | sifirla | goster ac|kapat   (kapatırsan cevaplar sohbete yazılır)
 PageUp / PageDown: uzun cevabı kaydır (Kontroller > Oyun AI'dan değişir)
 /ai temizle: panelleri kapat
TARİF PANELİ (solda)
 /ai tarif <eşya>   ·   /ai tarifpanel konum|x|y|dene   ·   /ai otomatiktarif ac|kapat

SORULAR
 /ai <soru>  (kısayol /yz)
 Kesin hesap: yapay zeka işlemi yazar, mod doğru sonucu hesaplar. Elle: /ai hesap ceil(1000/64)
   sabitler: stack=64 sandik=1728 dsandik=3456 shulker=1728; ceil floor round sqrt abs min max
 /ai eksik <eşya> [adet]   envanterine bakıp eksik malzemeyi listeler (ikonlu)
 /ai kisaltma ekle sh shulker kutusu   (liste, sil)
 /ai nokta ekle|sil|git|liste <ad>     koordinat defteri, "eve nasıl giderim" sorusunda AI'a verilir
 /ai hatirlat <dk> <mesaj>  (liste, sil)  oyunu kapatınca silinir
 /ai gecmis [n]   /ai sifirla (konuşma hafızası)

MODELLER
 /ai hizli    model sırasındaki ilk (en çok kotalı) modele geç
 /ai guclu    model_guclu satırındaki modele geç
 /ai modeller   /ai modelsira a,b,c   /ai model <ad>
 Kota dolunca (429) ya da model yoksa (404) mod sıradaki modele kendiliğinden geçer.
 /ai saglayici gemini|anthropic|openai|ollama   /ai yedek <ad|yok>
 /ai internet ac|kapat   /ai wiki ac|kapat   /ai ses ac|kapat
 Arama: Gemini'de ücretsiz katmanda kapalıysa mod aramasız dener ve Minecraft Wiki aramasına geçer.

SOHBET KAYDI
 /ai kayit ekle|cikar|liste|oku <oyuncu>   /ai ozet <oyuncu>
 Kayıtlar: config/oyunai/kayit/<oyuncu>.txt. Sadece sohbette gördüğün mesajlar. /ai ozet kullanınca
 mesajlar yapay zeka servisine gönderilir; sunucu kurallarına ve gizliliğe dikkat et.

NOTLAR
 - Tarifler ve piglin takas listesi oyunun kendi dosyalarından gelir. Köylü takasları yapay zekanın bilgisine dayanır.
 - Mod hiçbir paket göndermez, oyuna müdahale etmez; yalnızca arayüze yazar.
