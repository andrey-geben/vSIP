# Windows-клиент (legacy)

В репозитории сохранён старый Windows-клиент IP-телефонии на Python + Tkinter + PJSUA2 (PJSIP). Это отдельный SIP-софтфон; P2P-чата, WebRTC и видеозвонков в нём нет. Основное направление проекта — Android-приложение vSIP, описанное в [корневом README](../README.md).

## Возможности

- регистрация на SIP-АТС (например, FreePBX);
- исходящие и входящие аудиозвонки, завершение и удержание вызова;
- работа в системном трее;
- озвучка интерфейса через SAPI;
- аппаратный профиль ПК и локальный предпросмотр камеры.

**Видеозвонки не реализованы.** В интерфейсе есть только проверка камеры; видео в вызове не согласуется и не передаётся.

## Запуск

Требования: Windows 10/11, Python 3.12 (x64).

```powershell
.venv\Scripts\python.exe -m pip install -r requirements.txt
.venv\Scripts\python.exe vsip_client.py
```

Сборка EXE:

```powershell
.venv\Scripts\python.exe -m PyInstaller vsip_client.spec --clean --noconfirm
```

Результат: `dist\VSipClient.exe`.

## Конфигурация и логи

- Конфиг: `%APPDATA%\SipClient\config.json`
- Логи приложения: `%LOCALAPPDATA%\SipClient\logs\vsip.log`
- Лог PJSIP: `%LOCALAPPDATA%\SipClient\logs\pjsip.log`
- Кэш аппаратного профиля: `%LOCALAPPDATA%\SipClient\hw_profile_<user>.json`

Пароли сохраняются через Windows DPAPI (`CryptProtectData`) и привязаны к учётной записи Windows. Старый формат base64 читается для совместимости и заменяется при следующем сохранении. Старые конфиги с base64 не стоит распространять: это не шифрование.

## Управление

- Закрытие главного окна завершает приложение с корретной дерегистрацией и остановкой PJSIP.
- Сворачивание прячет окно в трей; выход — через меню трея.
- Входящий вызов показывается отдельным немодальным окном.
- Во время активного вызова регистрация и набор второго номера блокируются; входящий второй вызов получает `486 Busy Here`.
- Кнопка микрофона отключает захват звука в PJSIP.

## Тесты Python

```powershell
.venv\Scripts\python.exe -m unittest discover -s tests -v
```

## PJSIP внутри Windows-клиента

PJSIP работает в режиме `threadCnt=0`, `mainThreadOnly=True` и опрашивается из Tk каждые 20 мс через `libHandleEvents(0)`. Обработчики PJSIP, трея и фоновых потоков не вызывают Tk напрямую, а складывают события в `SipClient._ui_queue`. Сканирование камер и предпросмотр выполняются в отдельных потоках; PJSIP-API оттуда не вызывается.

NAT-поля Windows-клиента (`stun_server`, `enable_ice`, `enable_turn`, `turn_*`) относятся к старому софтфону. Android-архитектура P2P-режима использует публичный STUN и не использует TURN.
