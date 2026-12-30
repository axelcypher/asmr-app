# ASMR Media Player

Android-App zum Einschlafen und Entspannen mit ASMR-Inhalten, mit eigenem Server als Backend.

Kein Hörbuch-Player, sondern Fokus auf Sleep-Timer, Loops, Trigger-Filter und Offline-Nutzung.
Audiobookshelf wurde verworfen: das Datenmodell (Bücher/Podcasts) passt nicht zu einzelnen Clips
mit Trigger-Tags, und Inhalte sollen per yt-dlp direkt auf dem Server importiert werden.

## Aufbau

| Modul | Inhalt |
| --- | --- |
| `app/` | Android-App (Kotlin, Jetpack Compose) |
| `server/` | Backend (Kotlin, Ktor, SQLite), läuft als Docker-Container |
| `shared/` | API-Modelle, die App und Server gemeinsam nutzen |

## Server

- **Konten:** mehrere Benutzer mit eigenen Favoriten. Login per Passwort oder SSO (OIDC, z.B.
  Authentik). Session-Tokens werden nur gehasht gespeichert und laufen nach 180 Tagen ohne
  Nutzung ab. Ein neues Passwort meldet alle anderen Geräte des Kontos ab.
- **Erster Start:** ohne Konten legt der Server `admin` mit Zufallspasswort an und schreibt das
  Passwort in `admin-password.txt` im Datenordner. Nach der ersten Anmeldung ändern und die Datei löschen.
- **Bibliothek:** Titel, Creator, Länge, Trigger-Tags, Cover; Suche, Filter nach mehreren Tags,
  Creator und Favoriten, Sortierung nach Titel, Datum oder zufällig.
- **Neu:** Tracks tragen fünf Tage lang nach dem Hinzufügen das Kennzeichen "Neu", in der App und in der Weboberfläche.
  Die Dauer steht nur im Server (`NEW_FOR` in `ItemStore.kt`), die App braucht dafür kein Update.
- **Streaming:** `GET /api/items/{id}/audio` mit Range-Requests (Spulen in Media3, Downloads).
- **Import:** `POST /api/imports` mit einer URL; yt-dlp lädt Audio (ohne Neukodierung), Cover und
  Metadaten. Trigger-Tags werden aus Titel und Beschreibung abgeleitet. Doppelte Quellen werden
  erkannt. Adressen im Heimnetz lehnt der Server ab. Normale Konten sehen nur ihre eigenen Importe und dürfen
  höchstens 20 zugleich warten lassen; abbrechen geht in der Weboberfläche oder per `DELETE /api/imports/{id}`.
- **Speicher:** Audiodateien und Cover auf dem NAS (`/media`, NFS), Datenbank in `/data`.
- **Ordner:** Die Bibliothek spiegelt die Ordnerstruktur auf dem NAS (z.B. ein Ordner pro Creator);
  Admins legen Ordner an und verschieben Tracks. Neue Dateien findet ein Scan (beim Start, alle 30 min,
  per Knopf im Profil).
- **Cover:** Bild mit dem Namen des Tracks, sonst `cover.*`/`folder.*` im Ordner, sonst (bei Videos)
  ein Vorschaubild, sonst das Profilbild des Creators. Ein eigenes Bild je Track setzen Admins in der
  Weboberfläche oder per `PUT /api/items/{id}/cover` (Bild im Body).
- **Metadaten-Datei:** Titel, Creator und Bewertung stehen in `<name>.asmr.json` neben dem Track.
  Die App ändert nur diese Datei, nie den Dateinamen; der Scan liest sie, auch nach Datenbankverlust.
  Liegen `regen.mp3` und `regen.mp4` nebeneinander, bekommt jede ihre eigene (`regen.mp3.asmr.json`).
- **Bewertungsmatrix:** pro Track Stärke 0–10 je Trigger (Kisses, Talking, Licking, Scratching …);
  angezeigt werden nur Trigger über 0. Erkannte Trigger starten bei 5.
- **Beschneiden:** Admins markieren in der Weboberfläche (Track → Beschneiden) oder per MCP Teile, die der Player
  überspringt, z.B. Intros oder lange Pausen. Die Datei bleibt unverändert, die Marker gelten für alle, stehen auch in der
  Metadaten-Datei und lassen sich jederzeit ändern. „Pausen suchen“ schlägt stille Stellen vor. In der App ist der Track
  dann entsprechend kürzer, auch als Spur 2/3 und heruntergeladen; Downloads bekommen neue Marker, sobald die App den
  Server erreicht. App-Versionen ohne diese Funktion spielen weiter alles. Bei MP3 mit variabler Bitrate liest die App
  beim Streamen auch die übersprungenen Teile mit, damit jeder Schnitt genau sitzt;
  weites Vorspulen dauert bei ihnen dadurch länger (Downloads nicht). API: `PATCH /api/items/{id}` mit `skips`, `GET /api/items/{id}/pauses`.
- **Zugriff:** Admins schränken Ordner (samt Unterordnern) auf SSO-Gruppen und/oder einzelne
  Benutzer ein. Gesperrte Inhalte sind für andere unsichtbar, Admins sehen alles.
  Wandert ein gesperrter Ordner auf dem NAS woandershin, wandert die Sperre mit; im Zweifel sperrt der Server
  den neuen Ort und schreibt es ins Log.
- **Kuratierte Playlists:** Admins machen Konten zu Kuratoren (Weboberfläche → Benutzer). Neue Playlists
  eines Kurators sind für alle sichtbar und tragen in der App das Kennzeichen "Kuratiert"; bisher private bleiben
  privat, wenn der Admin sie beim Ernennen nicht ausdrücklich freigibt. Auf der Seite "Kuratiert" schränken Admins
  diese und andere geteilte Playlists wie Ordner auf SSO-Gruppen und/oder Benutzer ein. Die Regel gilt für die Playlist, nicht
  für ihre Tracks; Tracks aus gesperrten Ordnern fehlen darin für alle, die den Ordner nicht sehen.
- **Creator:** Links zu YouTube, Patreon, Fansly & Co. und ein Profilbild (Upload oder vom YouTube-Kanal).

### Quellen für den Import

Einzelne Beiträge von Patreon und Fansly lädt [gallery-dl](https://github.com/mikf/gallery-dl), jede andere
http(s)-Adresse geht an yt-dlp; eine eigene Liste erlaubter Seiten gibt es nicht. Maßgeblich ist die yt-dlp-Version im Image (`YTDLP_VERSION` im `server/Dockerfile`), alle
Seiten zeigt `yt-dlp --list-extractors` oder die
[Liste von yt-dlp](https://github.com/yt-dlp/yt-dlp/blob/master/supportedsites.md).

Angemeldet ist der Server höchstens bei Patreon und Fansly (siehe [Abo-Inhalte](#abo-inhalte-von-patreon-und-fansly)).
Überall sonst geht nur, was ohne Login abrufbar ist.

| Quelle | Import |
| --- | --- |
| YouTube | ja, öffentliche Videos; im Betrieb genutzt. Einzelne Videos scheitern mit `HTTP Error 403` |
| Patreon | einzelne Beiträge (`patreon.com/posts/…`) mit allen Clips; öffentliche ohne, Abo-Inhalte mit verbundenem Konto. Eingebettete Player (YouTube, Vimeo) über yt-dlp |
| Fansly | einzelne Beiträge (`fansly.com/post/…`) mit allen Clips, nur mit verbundenem Konto |
| SoundCloud, Soundgasm, Bandcamp, Mixcloud, Audiomack | von yt-dlp unterstützt |
| Vimeo, Dailymotion, Twitch, TikTok, Bilibili, Niconico, Rumble, Reddit, X, Instagram, Facebook | von yt-dlp unterstützt; manche Inhalte brauchen einen Login und gehen dann nicht |
| Direkter Link auf eine Audio- oder Videodatei, Seiten mit eingebettetem Player | meistens, über den allgemeinen Extraktor |
| Spotify, Deezer, Amazon Music und andere Dienste mit Kopierschutz (DRM) | nein |
| OnlyFans | nein |

Außer bei Patreon und Fansly entsteht pro Adresse höchstens ein Track. Zeigt sie auf eine Playlist oder
einen Kanal, wird nur der erste Eintrag geladen; der fertige Import weist darauf hin. Laufende Livestreams lehnt der
Server ab, ihre Aufzeichnung geht.

Was nicht geht, im Browser herunterladen und die Datei per `POST /api/uploads` hochladen oder in den
Medienordner legen.

### Abo-Inhalte von Patreon und Fansly

Ein Admin verbindet sein Konto in der App unter Profil → Abo-Inhalte: Die App öffnet die echte Anmeldeseite und
gibt danach nur die Sitzung an den Server (bei Patreon das Cookie `session_id`, bei Fansly den Header
`authorization`). „Mit Google anmelden“ funktioniert in diesem Fenster meist nicht. Als Notweg nimmt die
Weboberfläche unter Importe die Sitzung von Hand entgegen.

- **Speicherung:** verschlüsselt (AES-256-GCM) in der Datenbank, der Schlüssel liegt in `source-accounts.key` im
  Datenordner. Ein Datenbank-Dump allein reicht also nicht, eine Kopie des ganzen Datenordners schon. Fehlt die
  Datei nach einer Wiederherstellung, muss neu verbunden werden. API und MCP zeigen nur den Stand, nie die Sitzung.
- **Rechte:** Verbinden, trennen und mit einem verbundenen Konto importieren dürfen nur Admins. Importierte Clips
  liegen im Ordner des Creators und sind so sichtbar wie jeder andere Ordner.
- **Umfang:** Es kommt nur, was das Konto selbst ansehen darf und was Ton hat. Fansly-Vorschauen zählen nicht als
  Ersatz für den Clip, Kopierschutz wird nicht umgangen. Fehlen Clips eines Beitrags, steht das beim Import.
- **Stöbern:** Die Seite „Abos“ der Weboberfläche zeigt die neuen Beiträge der abonnierten Creator und importiert
  eine Auswahl (API: `GET /api/sources/{provider}/posts`, MCP: `list_subscription_posts`). Sie fragt Patreon und
  Fansly nur beim Öffnen, Aktualisieren und Nachladen. Beiträge ohne Audio und Video sind ausgeblendet; ob ein Video
  Ton hat, zeigt erst der Import.
- **Abgelaufen:** Lehnt die Seite die Sitzung ab, zeigen App, Weboberfläche und `list_source_accounts` das an.
- **Scheitern plötzlich alle Importe einer Seite,** hat sie vermutlich etwas geändert: `GALLERYDL_VERSION` im
  `server/Dockerfile` erhöhen.

### Zugang für Agenten (MCP)

`POST /mcp` spricht das Model Context Protocol (Streamable HTTP, zustandslos). Die Tools decken alles ab,
was die Weboberfläche kann, und rufen dafür dieselbe API mit denselben Rechten auf; dazu kommen:

- **Anhören und ansehen:** `listen_item` liefert einen Ausschnitt als MP3 (Stereo) direkt im Ergebnis,
  `view_item_frames` Einzelbilder eines Videos. `create_media_link` gibt einen Link ohne Anmeldung auf die
  Originaldatei (mit Range-Requests) oder einen Ausschnitt, eine Stunde gültig.
- **Hochladen:** `upload_clip` (Base64 oder Datei aus dem Chat) und `create_upload_link` für große Dateien,
  auch in Teilen. Vorhandene Dateien werden nie überschrieben.
- **Bilder:** `set_item_cover`, `set_creator_avatar` und `set_category_image` nehmen eine öffentliche
  Bildadresse, Base64 oder eine Datei aus dem Chat, `set_item_cover` auch ein Einzelbild des Videos.
- **Beschneiden:** `set_item_skips` setzt die Teile, die der Player überspringt, `find_pauses` findet stille Stellen, `listen_item` mit `applySkips` spielt das Ergebnis vor.
- **Klassifizieren:** `set_triggers` für mehrere Tracks auf einmal, Beschreibung des Inhalts (steht auch in
  der Metadaten-Datei), Filter `untagged` für Tracks ohne Trigger und `unrated` für alles, was noch niemand bewertet hat
  (jede Änderung der Trigger in App, Weboberfläche oder per Tool gilt als Bewertung).

Anmeldung per `Authorization: Bearer <ASMR_AGENT_API_KEY>`; der Schlüssel gilt für `/mcp` und die ganze API
und handelt als Konto `ASMR_AGENT_USER`, das eigene Favoriten und Playlists hat. Gesperrt wird der Zugang,
indem man den Schlüssel entfernt; ein gelöschtes Konto legt der nächste Start neu an. Danach auch die Benutzerliste prüfen: mit Admin-Rechten
kann ein Agent Konten anlegen und Passwörter setzen. Session-Tokens gehen ebenso.
Clients, die nur OAuth anbieten (z.B. ChatGPT), brauchen ein MCP-Gateway davor, das den Schlüssel ergänzt. Neue Funktionen der Weboberfläche
bekommen auch ein Tool in `mcp/McpTools.kt`.

Dieselben Funktionen ohne MCP: `GET /api/items/{id}/clip?start=&duration=`, `GET /api/items/{id}/frame?at=`,
`POST /api/items/{id}/link`, `POST /api/uploads?fileName=…` (Datei im Body), `POST /api/uploads/link`.

### SSO

Ablauf für die App: Die App öffnet `/api/auth/sso/start` im Custom Tab, der Server führt den
Authorization Code Flow mit PKCE gegen den Provider aus und leitet mit einem Einmal-Code auf
`de.axelcypher.asmr://sso` zurück. Die App tauscht den Code (zusätzlich per PKCE an die App
gebunden) gegen ein Session-Token.

Neue Identitäten werden wie bei DeckLedger über `ASMR_OIDC_ACCOUNT_MATCHING` zugeordnet:
`manual` (nur bereits verknüpfte), `email` (verifizierte E-Mail eines unverknüpften Kontos) oder
`auto_provision` (zusätzlich neues Konto anlegen). Mitglieder von `ASMR_OIDC_ADMIN_GROUP` werden
bei jedem Login Admin.

Im Provider (Authentik) als Redirect-URI eintragen: `https://<host>/api/auth/sso/callback`.

### Umgebungsvariablen

| Variable | Bedeutung | Standard |
| --- | --- | --- |
| `ASMR_PORT` | HTTP-Port | `8080` |
| `ASMR_DATA_DIR` | Datenbank, temporäre Downloads | `/data` |
| `ASMR_MEDIA_DIR` | Audiodateien und Cover | `/media` |
| `ASMR_PUBLIC_URL` | öffentliche Basis-URL, Pflicht für SSO; Basis der Links für Agenten, sonst zählt die Adresse der Anfrage | – |
| `ASMR_YTDLP` | Pfad zu yt-dlp | `yt-dlp` |
| `ASMR_GALLERYDL` | Pfad zu gallery-dl | `gallery-dl` |
| `ASMR_AGENT_API_KEY` | Schlüssel für Agenten, mindestens 32 Zeichen; leer schaltet den Zugang ab. Auch als Datei über `ASMR_AGENT_API_KEY_FILE` | – |
| `ASMR_AGENT_USER` | Konto, als das der Schlüssel handelt; fehlt es, legt der Server es als Admin ohne Passwort an | `agent` |
| `ASMR_SCAN_INTERVAL_MINUTES` | wie oft der Medienordner nach neuen Dateien durchsucht wird | `30` |
| `ASMR_MAX_UPLOAD_MB` | größte Datei beim Hochladen und beim Import per yt-dlp | `2048` |
| `ASMR_PASSWORD_LOGIN` | `false` schaltet die Anmeldung mit Benutzername und Passwort ab, nur mit eingerichtetem SSO | `true` |
| `ASMR_OIDC_CLIENT_ID` | aktiviert SSO | – |
| `ASMR_OIDC_CLIENT_SECRET` | leer bei Public Client | – |
| `ASMR_OIDC_CLIENT_SECRET_FILE` | Datei mit dem Client-Secret (z. B. `/run/secrets/asmr_oidc_client_secret`); ein gesetztes `ASMR_OIDC_CLIENT_SECRET` gewinnt, eine leere Datei gilt als nicht gesetzt, eine unlesbare bricht den Start ab | – |
| `ASMR_OIDC_DISCOVERY_URL` | `.well-known/openid-configuration` des Providers | – |
| `ASMR_OIDC_PROVIDER_NAME` | Name auf dem Login-Button | `SSO` |
| `ASMR_OIDC_SCOPES` | angefragte Scopes | `openid email profile` |
| `ASMR_OIDC_USERNAME_CLAIM` | Claim für den Benutzernamen | `preferred_username` |
| `ASMR_OIDC_ADMIN_GROUP` | Gruppe (Claim `groups`) für Admin-Rechte | – |
| `ASMR_OIDC_ACCOUNT_MATCHING` | `manual`, `email`, `auto_provision` | `auto_provision` |

### Deployment

Die Workflow-Datei `.github/workflows/server.yml` testet den Server, baut das Image
`ghcr.io/axelcypher/asmr-server` und setzt den neuen `sha-…`-Tag in
`axelcypher/gitops-homelab` (`apps/docker/asmr-server/prod.env`). Komodo deployt von dort per
Resource Sync auf `vm-docker-01`. Dafür braucht das Repo die Secrets `DEPLOY_APP_ID` und
`DEPLOY_APP_PRIVATE_KEY` einer GitHub-App mit Schreibrecht auf gitops-homelab; ohne sie warnt der Workflow
nur und deployt nicht.

## App-Features

Teils umgesetzt, teils geplant.

### Bibliothek

- Grid/Liste mit Cover, Creator, Länge
- Filter nach Trigger-Tags (Mehrfachauswahl), Creator, Länge
- Suche, Favoriten, zuletzt gehört
- "Zufällig"-Button: Zufallstitel aus dem aktuellen Filter
- Import per URL (auch über "Teilen" aus der YouTube-App)

### Player

- Play/Pause, Seek, ±15 s
- Loop (Einzeltitel / Playlist), Shuffle, Gapless Playback
- Lautstärke-Normalisierung (die Creator sind sehr unterschiedlich laut)
- Lockscreen- und Notification-Controls, Kopfhörer-/Bluetooth-Tasten
- Android Auto (optional)

### Sleep-Timer

- Presets 15 / 30 / 45 / 60 / 90 min, Ende des Titels
- Einstellbares Fade-Out (1–5 min)
- Shake-to-extend (+10 min)
- Optional: Schwarz-/Dim-Modus, automatisch "Nicht stören"

### Offline

- Downloads einzelner Items / Playlists
- Automatischer Download von Favoriten (nur WLAN)
- Speicherlimit und Auto-Cleanup

### Zusatzspuren (Spur 2 und 3) ✔

- Zwei beliebige Items der Bibliothek laufen im Loop unter der Hauptspur, je mit Schalter und eigener
  Lautstärke; sie folgen Play/Pause und werden vom Sleep-Timer mit ausgeblendet
- Auch die Hauptspur hat einen eigenen Lautstärkeregler, zum Abmischen
- Knopf „Spuren“ unten (Leiste und Player) öffnet ein Flyout, das zeigt, welche Spuren gerade laufen;
  dort lassen sich Spuren hinzufügen, wechseln und entfernen
- Alternativ: Track lange antippen → „Als Spur 2/3 dazulegen“, oder eine Ambiente-Kachel antippen
  (nimmt die nächste freie Spur)

## MVP

1. Login + Bibliothek anzeigen ✔
2. Streaming mit Media3 inkl. Lockscreen ✔
3. Sleep-Timer mit Fade-Out ✔
4. Loop + Shuffle ✔
5. Tag-Filter ✔
6. Offline-Downloads ✔

## Offene Fragen

- Fortschritt merken: nur für lange Items (etwa > 30 min)?

## Entwicklung

Voraussetzungen: Android Studio (bringt JDK und SDK mit), compileSdk 37.

```sh
./gradlew testDebugUnitTest :server:test assembleDebug
# Server lokal starten (yt-dlp und ffmpeg im PATH für Importe)
ASMR_DATA_DIR=./tmp/data ASMR_MEDIA_DIR=./tmp/media ./gradlew :server:run
```

### Release-Signatur

- Keystore und Passwörter liegen außerhalb des Repos unter `~/.keystores/`
  (`asmr-app-release.jks`, `asmr-app-keystore.properties`). Lokale Release-Builds lesen sie
  automatisch.
- GitHub Actions nutzt die Repo-Secrets `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`,
  `ANDROID_KEY_ALIAS` und `ANDROID_KEY_PASSWORD`.
- Jeder Push auf `main` baut ein signiertes APK (Artefakt und Nightly-Release); ein Tag `v*` erzeugt
  ein stabiles GitHub-Release.
- Den Keystore sicher sichern: ohne ihn lassen sich installierte Versionen nicht mehr updaten.

### Auto-Update

Die App prüft beim Start die GitHub-Releases (Kanal im Profil wählbar):

- **Stabil:** Releases aus Tags `v*`
- **Nightly:** Vorab-Release `nightly`, das jeder Push auf `main` ersetzt

Die CI setzt `versionCode` auf die Run-Nummer und benennt das APK `asmr-player-<versionCode>.apk`;
die App vergleicht diese Nummer mit der eigenen.
