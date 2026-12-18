Metehan - Android TV (ExoPlayer)
=================================
GitHub ile APK derleme (bilgisayarda kurulum gerekmez)
 1. github.com'da yeni repo ac (ornek: metehan-tv).
 2. Bu klasorun ICINDEKI her seyi yukle. ONEMLI: .github klasoru da gitmeli.
    (Web arayuzunde "Add file > Upload files" bazen gizli klasoru atlar.
     Atlarsa: "Add file > Create new file", adina  .github/workflows/build.yml  yaz,
     build.yml icerigini yapistir.)
 3. Repo > Actions > "Build APK" > Run workflow.
 4. Bitince calismanin icinde "Artifacts" > iptv-player-apk indir > zip icinde app-debug.apk.

TV'ye kurulum
 - TV'de Gelistirici secenekleri > USB hata ayiklama / ag hata ayiklama ac.
 - adb connect TV_IP   ->   adb install -r app-debug.apk
 - ya da APK'yi USB bellege koy, TV'de dosya yoneticisiyle ac.

Not: TV'yi kabloyla baglarsan donma ihtimali cok azalir.
