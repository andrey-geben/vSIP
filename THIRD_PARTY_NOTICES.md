# Сторонние компоненты

vSIP использует сторонние библиотеки. Их условия распространяются на
соответствующие компоненты; этот файл — краткая карта, а не замена полным
текстам лицензий из upstream-пакетов.

| Компонент | Где используется | Лицензия / примечание |
|---|---|---|
| [PJSIP / pjproject](https://www.pjsip.org/licensing.htm) | Android SIP-режим (`pjsip-android`), Windows legacy-софтфон (`pjsua2-wheel`) | Двойная: GPL v2 или (по выбору) любая более поздняя версия, либо коммерческая лицензия PJSIP. |
| [VoiSmart pjsip-android](https://github.com/VoiSmart/pjsip-android) | Android: Maven-артефакт `com.github.VoiSmart:pjsip-android` | Упаковка/сборка — Apache 2.0; внутри поставляется PJSIP и его зависимости, см. их лицензии. |
| [WebRTC-SDK for Android](https://github.com/webrtc-sdk/webrtc) | Android: `io.github.webrtc-sdk:android` | Google WebRTC — BSD; внутри также есть компоненты под Apache 2.0 и другими лицензиями (см. NOTICE артефакта). |
| [ZXing Core](https://github.com/zxing/zxing) / [ZXing Android Embedded](https://github.com/journeyapps/zxing-android-embedded) | Android: генерация и сканирование QR | Apache License 2.0. |
| AndroidX, Jetpack Compose, Kotlin | Android | Преимущественно Apache License 2.0; отдельные компоненты — под лицензиями их авторов. |
| [qrcode-generator 2.0.4](https://github.com/kazuhikoarase/qrcode-generator) | `desktop/vendor/qrcode.mjs` | MIT; текст — в `desktop/vendor/qrcode-LICENSE.txt`, заголовок также сохранён в файле. |
| Python-пакеты Windows legacy-клиента | `requirements.txt` | У каждого пакета своя лицензия; `pjsua2-wheel` использует PJSIP (GPL). |

## Почему у проекта GPL-2.0-or-later

Открытая версия PJSIP распространяется под **GPL v2 или любой более
поздней версией**. Android-клиент и Windows legacy-софтфон компонуются с
PJSIP, поэтому для открытой публикации выбрана совместимая лицензия
**GPL-2.0-or-later** (см. [LICENSE](LICENSE)).

Если планируется распространять сборки с PJSIP на проприетарных условиях,
потребуется отдельная коммерческая лицензия PJSIP; смена только файла
`LICENSE` этого не меняет. Эта заметка не является юридической
консультацией.
