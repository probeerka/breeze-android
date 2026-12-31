# Выпуск релиза Breeze

Пошаговый регламент выпуска релизной версии клиента **Breeze** по тегу вида `v*`.
Сборка, публикация в GitHub Releases и выкладка APK на VPS полностью автоматизированы
workflow'ом [`.github/workflows/build-apk.yml`](../.github/workflows/build-apk.yml).

## 0. Предварительные требования

В настройках репозитория (**Settings → Secrets and variables → Actions**) должны быть заданы:

| Secret | Назначение |
|---|---|
| `KEYSTORE_BASE64` | подписной keystore в base64 (релизы подписываются им же) |
| `KEYSTORE_PASSWORD` | пароль хранилища ключей |
| `KEY_ALIAS` | алиас ключа |
| `KEY_PASSWORD` | пароль ключа |
| `FDROID_HOST` | адрес VPS для выкладки APK |
| `PORT` | SSH-порт VPS |
| `FDROID_USER` | пользователь SSH на VPS |
| `FDROID_SSH_KEY` | приватный SSH-ключ для SCP |
| `FDROID_RELEASE_TARGET` *(опционально)* | каталог для релизных APK; по умолчанию `/data/fdroid/releases/` |

## 1. Подготовка в Git

1. Убедитесь, что находитесь в актуальной интеграционной ветке `trunk`
   (ветка `upstream` — статичный эталон Conversations, её не трогаем):

   ```powershell
   git checkout trunk
   git pull origin trunk
   ```

2. Если в работе были проверенные фичи-ветки, смержите их в `trunk` **с сохранением
   merge-коммита** (`--no-ff`) — так история релиза остаётся читаемой:

   ```powershell
   git merge --no-ff feature/example-feature
   ```

3. Прогоните быструю проверку компиляции локально (должна завершиться с кодом возврата 0):

   ```powershell
   .\gradlew.bat compileCheogramFreeDebugJavaWithJavac -q
   ```

4. Запушьте `trunk` на origin:

   ```powershell
   git push origin trunk
   ```

## 2. Синхронизация сервера Prosody (только если менялся XEP-0901)

Если в релиз попадают изменения отложенных сообщений (`urn:custom:scheduled:1`),
синхронизируйте серверный модуль:

1. Скопируйте актуальный [`scheduled_messages.lua`](../scheduled_messages.lua) из корня
   репозитория в каталог модулей Prosody (например, `/usr/lib/prosody/modules/` или
   `custom_plugins`) и убедитесь, что модуль включён в VirtualHost:
   `modules_enabled = { "scheduled_messages" }`.

2. Сверьте версию модуля с версией спецификации
   ([`docs/xep-0901-scheduled-messages.md`](xep-0901-scheduled-messages.md)):
   в файле должна быть строка `local MODULE_VERSION = "1.1.0";` (актуальная версия —
   **1.1.0**).

3. Перезагрузите модуль без рестарта сервера:

   ```bash
   prosodyctl shell module reload scheduled_messages
   ```

4. Проверьте, что сервер анонсирует обе фичи (`urn:custom:scheduled:1` и легаси
   `urn:custom:scheduled`) в disco#info хоста и bare JID пользователя — см. раздел 2
   спецификации XEP-0901.

## 3. Запуск релиза по тегу

Релиз запускается созданием аннотированного тега вида `vMAJOR.MINOR.PATCH` на коммите
в `trunk` и его отправкой на origin. Workflow срабатывает на любой `push`, а тег `v*`
включает релизный режим:

```powershell
git checkout trunk
git pull origin trunk
git tag -a v1.0.0 -m "Breeze v1.0.0"
git push origin v1.0.0
```

Далее следите за ходом сборки во вкладке **Actions** (workflow «Build APK»).

Перевыпуск того же тега (если нужно): удалите тег локально и на origin
(`git tag -d v1.0.0`, `git push origin :refs/tags/v1.0.0`), исправьте состояние и
создайте тег заново.

## 4. Что происходит автоматически

При пуше тега `v*` workflow выполняет:

1. **Определение режима** (шаг `Set release metadata`): `IS_RELEASE=true`,
   `VERSION_TAG` = имя тега без префикса `v` (например, `1.0.0`),
   `VERSION_SUFFIX=""` — dev-суффиксы вида `+branch.N` к релизу **не добавляются**.
2. **Сборку подписанного release APK** (`assembleCheogramFreeRelease`) с keystore из
   секретов; имя файла — `breeze-<VERSION_TAG>-b<GITHUB_RUN_NUMBER>.apk`
   (например, `breeze-1.0.0-b42.apk`).
3. **Публикацию в GitHub Releases** (`softprops/action-gh-release@v2`): создаётся
   релиз для тега с автогенерируемыми заметками (`generate_release_notes: true`) и
   прикреплённым APK.
4. **Формирование changelog** `dist/<versionCode>.txt` рядом с APK: для релиза —
   список коммитов от предыдущего тега `v*` (или последние 15 коммитов, если тегов
   ещё не было). Файл загружается артефактом и выкладывается на VPS вместе с APK.
5. **Выкладку APK и changelog на VPS** по SCP в `/data/fdroid/releases/` (или в
   каталог из секрета `FDROID_RELEASE_TARGET`, если он задан).

Для сравнения: обычные сборки веток (nightly) получают суффикс `+<метка-ветки>.<номер-сборки>`,
имя `breeze-<метка>-b<N>.apk`, changelog с заголовком `Ветка: <имя> (<sha>)` и списком
коммитов ветки относительно `origin/trunk` (для пуша в сам `trunk` — последние 5
коммитов), и выкладываются в `/data/fdroid/nightly/updates/`.

### Замечания по версионированию

- `versionCode` вычисляется в шаге `Set release metadata` как `42026 + <номер запуска>`
  (env `VERSION_CODE`) и передаётся в Gradle через `-PversionCode`; он монотонно растёт
  между сборками, чего требует F-Droid для обновлений. То же значение используется для
  имени changelog-файла `<versionCode>.txt`.
- Базовое `versionName` берётся из `git describe`; при checkout тега HEAD точно на теге,
  поэтому describe-значение совпадает с именем тега (например, `v1.0.0`).
- В `build.gradle` поддерживаются только `-PversionCode` и `-PversionNameSuffix`
  (см. блок `defaultConfig`); отдельный флаг `-PversionName` не обрабатывается, поэтому
  чистота релизной версии обеспечивается пустым `VERSION_SUFFIX`.
- Флавор `free` задаёт собственный суффикс `+free` на уровне product flavor
  (`playstore` — `+playstore`); это поведение определяется самим `build.gradle`.

## 5. Пользовательский F-Droid-репозиторий на VPS (опционально)

Каталог `/data/fdroid/releases/` — приёмник релизных APK из тегов. Если хотите, чтобы
пользователи получали именно релизы (а не веточные сборки из `/data/fdroid/nightly/updates/`),
поднимите над этим каталогом второй инстанс репозитория:

1. **Сгенерируйте индекс репозитория.** F-Droid-клиентам нужен валидный индекс
   (`index.xml` / `index-v1.json`, иконки), а не просто набор APK. На VPS выполните
   `fdroid update` для конфигурации, указывающей на `/data/fdroid/releases/` как на
   каталог репозитория (инструмент `fdroidserver` из пакета `fdroidserver`).
   Команду удобно поставить в cron или запускать вручную после каждого релизного тега.

2. **Раздавайте каталог через Caddy** (или любой static-сервер). Пример Caddyfile:

   ```caddyfile
   releases.example.com {
       root * /data/fdroid/releases
       file_server
   }
   ```

   После этого репозиторий доступен по адресу `https://releases.example.com/`
   (индекс и APK отдаются из того же каталога).

3. **Подключите репозиторий в клиенте**: добавьте адрес
   `https://releases.example.com/` в настройки сторонних репозиториев F-Droid в Breeze.
   Можно оставить и основной репозиторий с `/data/fdroid/nightly/updates/` — клиент будет
   предлагать обновления из обоих источников, выбирая наибольший `versionCode`.

Альтернатива Caddy — второй инстанс `fdroid server` (отдельный процесс со своим
config-каталогом и портом), корнем репозитория которого служит
`/data/fdroid/releases/`; тогда Caddy проксирует запросы на его порт.

## 6. Метаданные и иконка F-Droid на VPS

Комплект метаданных лежит в [`docs/fdroid-metadata/`](fdroid-metadata/): иконка
`icon.png` (512×512) и каталог `org.breezexmpp.android/` с описаниями для локалей
`ru-RU` и `en-US` (`title.txt`, `short_description.txt`, `full_description.txt`).
Workflow выкладывает на VPS только APK и changelog `<versionCode>.txt`; метаданные
копируются на сервер вручную при их изменении.

1. Скопируйте комплект в оба корня репозитория (релизный и nightly):

   ```bash
   rsync -av docs/fdroid-metadata/ <user>@<vps>:/data/fdroid/
   rsync -av docs/fdroid-metadata/ <user>@<vps>:/data/fdroid/nightly/
   ```

   В каждом корне ожидаются `icon.png` и `org.breezexmpp.android/{ru-RU,en-US}/*.txt`.
   Если генератор индекса ждёт стандартную раскладку fdroidserver, перенесите иконку
   в `icons/org.breezexmpp.android.png`.

2. Добавьте обработку `*.txt` в циклы `inotifywait` обоих контейнеров (`fdroid` и
   `fdroid-nightly`), чтобы изменение метаданных или arrival нового changelog
   запускали пересборку индекса так же, как новый APK:

   ```bash
   inotifywait -m -r -e close_write --format '%w%f' /data/fdroid/ |
   while read -r CHANGED; do
     case "$CHANGED" in
       *.apk|*.txt) fdroid update ;;  # адаптируйте под свой скрипт контейнера
     esac
   done
   ```

   Повторите для контейнера `fdroid-nightly` с каталогом `/data/fdroid/nightly/`.

## 7. Чек-лист релиза

- [ ] `trunk` актуальна, все проверенные `feature/*` смержены через `--no-ff`
- [ ] `.\gradlew.bat compileCheogramFreeDebugJavaWithJavac -q` — успешно
- [ ] (если менялся XEP-0901) `scheduled_messages.lua` обновлён, `MODULE_VERSION` сверен,
      модуль перезагружен на Prosody
- [ ] Тег `vX.Y.Z` создан и запушен
- [ ] Workflow «Build APK» отработал зелёным
- [ ] APK и changelog `<versionCode>.txt` опубликованы в GitHub Releases и лежат в `/data/fdroid/releases/`
- [ ] (если менялись описания) метаданные скопированы в `/data/fdroid/` и `/data/fdroid/nightly/`
- [ ] (если используется свой репозиторий) `fdroid update` выполнен, индекс обновлён
