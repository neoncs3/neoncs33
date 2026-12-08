# Neon Live TV Auto-Failover

Bu klasör, CloudStream Android uygulamasına yalnızca canlı TV bağlantılarında otomatik kaynak değiştirme özelliği ekler.

## Nasıl çalışır?

- XtreamIPTV / NeonHub, kanal için tek bir **Otomatik** kaynak gönderir.
- HLS, TS, alan adı alternatifleri ve kayıtlı alternatif kanal adresleri eklentinin dahili bağlantı verisinde tutulur.
- Neon oynatıcı, ilk bağlantı gerçek oynatma hatası verirse listedeki bir sonraki adresi dener.
- Kullanıcı kaynak listesindeki HLS veya TS seçeneklerini görmez.
- İşlem yalnızca Neon canlı TV bağlantılarında etkinleşir; film ve dizi bağlantılarına uygulanmaz.

## Derleme ve kurulum

GitHub Actions içindeki **Neon Player - Canlı TV Otomatik Kaynak** iş akışı, sabitlenmiş CloudStream kaynak koduna yamayı uygular ve test APK'sını üretir. APK, Actions çalışma sayfasındaki **Artifacts** bölümünden alınır.

Bu test derlemesi ayrı paket kimliğiyle oluşturulur; mevcut CloudStream kurulumu kaldırılmadan yan yana kurulabilmesi amaçlanmıştır. NeonHub veya XtreamIPTV eklentisinin güncel cs3 sürümü de ayrıca kurulmalıdır.

## Test sınırı

Actions derlemesi kaynak yamasının uygulanabildiğini ve Android APK'sının derlenebildiğini doğrular. Gerçek yayın geçişi, erişilebilir ve birincil adresi bilerek hata verecek şekilde ayarlanmış bir IPTV kanalında cihaz üzerinde doğrulanmalıdır. Sağlayıcı tüm alternatif URL'leri kapatmışsa oynatıcı çalışır bir yayın oluşturamaz.
