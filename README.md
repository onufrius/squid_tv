# Shmel_TV

Android VPN-клиент для маршрутизации трафика через HTTP, HTTPS или SOCKS5-прокси. Минимальная версия ОС — Android 10 (API 29); приложение также объявляет TV launcher entry.

[История изменений](./CHANGELOG.md)

Последняя собранная версия: `1.0.221059801`

При успешной Gradle-сборке номер версии приложения меняется и эта строка автоматически обновляется.

Настройки позволяют создавать несколько профилей, выбирать рабочий профиль, проверять соединение с прокси, включать маршрутизацию всего устройства или выбранных приложений и просматривать статистику VPN-сессии. Профили и пароли хранятся в зашифрованном хранилище приложения. Если данные нельзя расшифровать, приложение не удаляет их автоматически и предлагает подтверждённый ручной сброс.

При пустых полях логина и пароля подключение выполняется без авторизации. При потере связи VPN остаётся включённым и повторно проверяет прокси при смене сети и каждые 30 секунд.

VPN-движок — sing-box 1.14.10. HTTP-прокси передаёт HTTP и HTTPS через CONNECT; для профиля HTTPS соединение до самого прокси дополнительно защищено TLS. SOCKS5 передаёт TCP-соединения. UDP/443 отклоняется, чтобы приложения могли перейти с QUIC на TCP; другой UDP-трафик не передаётся. UDP ASSOCIATE и TLS-обёртка до SOCKS5-сервера не поддерживаются, поэтому учётные данные SOCKS5 без TLS не шифруются при передаче. Системный DNS Android использует IPv4 DNS физической сети, адрес которого исключён из маршрутов TUN: на Android 10–12 назначается только первый DNS-сервер, чтобы ограничить число маршрутов; на Android 13+ исключаются все назначенные DNS-серверы. Запросы к другим DNS-адресам, попавшие в TUN, sing-box отправляет напрямую, не через прокси. Произвольный DoH-трафик приложений не распознаётся как DNS и маршрутизируется как HTTPS.

Главный экран показывает локальный IP, публичный IP напрямую и через подключённый прокси; для публичного адреса используется `api.ipify.org`. Проверка настроек проверяет TCP CONNECT к `www.youtube.com:443` и отдельное TCP-соединение к адресу проверки, но не подтверждает работу приложений или UDP/QUIC. Списки исключений `NO_PROXY`, плитка Quick Settings и импорт/экспорт конфигурации в этой сборке не включены.

Экран ТВ-приложения добавлен в манифест, но интерфейс и управление пультом следует проверить на целевой приставке. VPN можно остановить из системного уведомления. При первом запуске Android запросит разрешение на создание VPN.

## Сборка

Требуется JDK 17 и Android SDK Platform 36. APK собирается только для ABI `armeabi-v7a`, соответствующей 32-разрядной ОС целевой приставки Qupi Start Plus.

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew assembleDebug
```

Текущий APK находится в `app/build/outputs/apk/debug/` и называется `Shmel_TV-<версия>.apk`. Каждая сборка также архивируется в `apk-archive/`; предыдущие APK сохраняются при последующих сборках. APK остаются локальными файлами и исключены из Git, поскольку размер сборки с sing-box превышает лимит GitHub в 100 МБ на файл.

При удалении приложения из списка недавних VPN-служба останавливается вместе с TUN-интерфейсом.

Для локальной сборки создайте `local.properties`:

```properties
sdk.dir=/opt/android-sdk
```

`app/libs/libbox.aar` содержит sing-box 1.14.10 (upstream commit `b6687472371b340a3eb800beeba34d899c5df659`) для ABI `armeabi-v7a`, `arm64-v8a` и `x86_64`; в APK попадает только `armeabi-v7a`. Код распространяется на условиях GPL-3.0-or-later; лицензия приложения находится в [LICENSE](./LICENSE), дополнительное уведомление upstream — в [app/libs/LICENSES/sing-box.txt](./app/libs/LICENSES/sing-box.txt). Исходный код соответствующей версии доступен в [репозитории sing-box](https://github.com/SagerNet/sing-box/tree/b6687472371b340a3eb800beeba34d899c5df659).

Для пересборки AAR требуются Go 1.26.12, JDK 17, Android SDK и NDK, а также `github.com/sagernet/gomobile` v0.1.12. Из корня checkout sing-box на указанном commit выполните:

```bash
go install github.com/sagernet/gomobile/cmd/gomobile@v0.1.12
go install github.com/sagernet/gomobile/cmd/gobind@v0.1.12
gomobile init
gomobile bind -o /path/to/squid_tv/app/libs/libbox.aar \
  -target android/arm,android/arm64,android/amd64 \
  -androidapi 24 -javapkg=io.nekohasekai -libname=box \
  -trimpath -buildvcs=false \
  -ldflags='-X github.com/sagernet/sing-box/constant.Version=1.14.10 -X runtime.godebugDefault=multipathtcp=0,tlssha1=1 -checklinkname=0 -s -w -buildid=' \
  -tags=badlinkname,tfogo_checklinkname0,http2legacy \
  ./experimental/libbox
```