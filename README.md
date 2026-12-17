# LiveRec

Application Android pour enregistrer des flux vidéo en direct (HLS `.m3u8`, RTMP, RTSP, YouTube Live, Twitch, TikTok Live, Kick, etc.) en **MP4 H.264 / AAC** via **yt-dlp** et **FFmpeg** d'une simple pression sur **REC**.

## Compilation automatique (APK)
Chaque push sur `main` déclenche `.github/workflows/build-apk.yml`, compile l'APK avec Gradle 8.11.1 et le publie dans **GitHub Releases** et **Actions Artifacts**.
