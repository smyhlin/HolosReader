<div align="center">

# HolosReader

**Швидка Android-читалка EPUB із нейромережевим озвученням — офлайн на телефоні або на твоєму домашньому ПК.**

[![Latest Release](https://img.shields.io/github/v/release/smyhlin/HolosReader?display_name=tag&style=flat-square)](https://github.com/smyhlin/HolosReader/releases/latest)
[![Build APK](https://img.shields.io/github/actions/workflow/status/smyhlin/HolosReader/build-apk.yml?branch=main&label=build&style=flat-square)](https://github.com/smyhlin/HolosReader/actions/workflows/build-apk.yml)
[![Android](https://img.shields.io/badge/Android-10%2B%20(API%2029%E2%80%9335)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/smyhlin/HolosReader/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=flat-square)](LICENSE)

[English](README.md) · **Українська** · [Посібник користувача](docs/USER_GUIDE.uk.md) · [FAQ](docs/FAQ.uk.md) · [Сервер для домашнього ПК](https://github.com/smyhlin/HolosReaderServer)

</div>

HolosReader — легка читалка EPUB 2 / EPUB 3 для довгих ранобе, вебновел і звичайних книжок. Вона миттєво відкриває томи на 1 500+ розділів і читає їх вголос живим нейромережевим голосом — без підписок, хмарних акаунтів і зайвого сміття.

## Два способи запускати нейромережеве озвучення (TTS)

- **Повністю офлайн на телефоні:** [HolosTTS](https://github.com/patriotyk/HolosTTS) (студійний FP32 або легкий INT8) та **Supertonic 3** (44,1 кГц) працюють прямо на Android через ONNX Runtime. Після завантаження моделі інтернет не потрібен.
- **На домашньому ПК чи сервері ([HolosReaderServer](https://github.com/smyhlin/HolosReaderServer)):** Хочеш максимальну якість без навантаження на батарею телефона? Запусти легкий нативний C++20-сервер на своєму Linux-ПК чи міні-сервері. Додаток сам знайде його в домашній Wi-Fi мережі (або підключиться через HTTPS), транслюватиме озвучення наживо й зможе рендерити цілі розділи в офлайн-аудіо в дорогу.

---

## Що всередині

### Бібліотека та додавання книжок

<table>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/library-grid.webp" alt="Бібліотека сіткою" width="260" />
    </td>
    <td valign="top">
      <h4>Полиця обкладинок для великих циклів</h4>
      <p>Головний екран одразу показує твої книжки з пошуком, прогресом читання та кількістю розділів. Навіть гігантські вебновели на 1 400–6 000+ розділів індексуються один раз у SQLite й надалі відкриваються за мілісекунди.</p>
      <p>Унизу завжди під рукою мініплеєр — можна продовжити слухати в один дотик, не заходячи в книгу.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/library-list.webp" alt="Бібліотека списком" width="260" />
    </td>
    <td valign="top">
      <h4>Компактний список</h4>
      <p>Якщо важливіше бачити деталі, перемкнися на список: тут одразу видно повні назви, авторів, короткий опис, кількість розділів і точний відсоток прочитаного.</p>
      <p>Кнопка <strong>+ Імпортувати книги</strong> завжди знизу, щоб швидко докинути нові томи.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/import-sources.webp" alt="Джерела імпорту книжок" width="260" />
    </td>
    <td valign="top">
      <h4>Імпорт звідусіль</h4>
      <p>Додавай окремі файли <code>.epub</code>, відкривай книжки напряму з Google Диску або завантажуй усю папку з EPUB одним пакетом.</p>
      <p>Крім локальних файлів, читалка вміє працювати з <strong>каталогами OPDS</strong>, <strong>вебпосиланнями</strong> (з попереднім переглядом статті), підписками <strong>RSS / Atom / JSON Feed</strong> і навіть збирати книгу з тексту в буфері обміну.</p>
    </td>
  </tr>
</table>

### Спокійне читання без зайвого

<table>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/reader-view.webp" alt="Екран читалки" width="260" />
    </td>
    <td valign="top">
      <h4>Повноекранна читалка</h4>
      <p>Нічого зайвого на екрані: акуратна верстка EPUB із заголовками, цитатами, таблицями, LitRPG-вікнами статусу, ілюстраціями з масштабуванням і 9 темами оформлення.</p>
      <p>Під час озвучення маркер 1:1 підсвічує слово, яке звучить прямо зараз. У кінці чи на початку розділу достатньо потягнути сторінку, щоб перейти до сусіднього розділу, а нижня панель дає швидкий доступ до яскравості, перемотки, шрифтів і аудіо.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/toc-bookmarks.webp" alt="Зміст і закладки" width="260" />
    </td>
    <td valign="top">
      <h4>Миттєвий пошук по змісту та закладки</h4>
      <p>Пошук розділу працює миттєво навіть у книжках на тисячі глав. Поточна позиція завжди виділена в списку, є кнопка швидкого повернення до неї та окрема вкладка для збережених закладок.</p>
    </td>
  </tr>
</table>

### Аудіоплеєр і нейромережеві голоси

<table>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/audio-player.webp" alt="Аудіоплеєр" width="260" />
    </td>
    <td valign="top">
      <h4>Плеєр у стилі текстів пісень</h4>
      <p>Поточний абзац винесено в центр, а наступний видно нижче для контексту. Є повзунок часу, режим <strong>АВТО</strong> для переходу між розділами, повтор відрізка <strong>A–B</strong>, регулювання швидкості та таймер сну на 14 пресетів.</p>
      <p>Пункт <strong>Офлайн-аудіо розділу</strong> дозволяє заздалегідь зберегти озвучений розділ у памʼять телефона (згенерувавши його на телефоні або на домашньому ПК через <a href="https://github.com/smyhlin/HolosReaderServer">HolosReaderServer</a>) і слухати без витрати ресурсів.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/tts-models.webp" alt="Вибір моделі TTS" width="260" />
    </td>
    <td valign="top">
      <h4>Модель під можливості твого телефона</h4>
      <p>HolosReader сам оцінює процесор, ОЗП і GPU та підказує найкращий варіант:</p>
      <ul>
        <li><strong>HolosTTS FP32 (Студійна)</strong> — повноточна українська нейромережа з найчистішою інтонацією та 27 голосами.</li>
        <li><strong>Supertonic 3 (44,1 кГц)</strong> — чиста мультимовна модель на 10 виразних голосів.</li>
        <li><strong>HolosTTS INT8 (Швидка)</strong> — легша квантована модель (~320 МБ) для кращої автономності та слабших чипів.</li>
      </ul>
      <p>Завантаження відбувається у фоні, а перемикатися між моделями можна будь-коли.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/adaptive-voices.webp" alt="Адаптивна озвучка та голоси" width="260" />
    </td>
    <td valign="top">
      <h4>Окремі голоси для ролей і клонування голосу</h4>
      <p>Увімкни <strong>Адаптивну озвучку</strong>, і книга зазвучить майже як аудіовистава: окремий голос для <strong>Оповідача</strong>, окремий для повідомлень <strong><code>[Системи]</code></strong> і свій голос для <strong><code>— / «»</code> Діалогів</strong>. У межах одного розділу можна навіть поєднувати Holos FP32 і Supertonic 3.</p>
      <p>Голоси зручно фільтрувати (усі / жіночі / чоловічі) й прослуховувати перед вибором, а кнопка <strong>Додати власний голос із WAV</strong> дозволяє клонувати будь-який голос із короткого чистого запису.</p>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/onnx-addons-highlight.webp" alt="Додаткові ONNX-модулі та підсвічування" width="260" />
    </td>
    <td valign="top">
      <h4>Додаткові ONNX-модулі та підсвічування тексту</h4>
      <p>Тонке налаштування звучання і візуального супроводу:</p>
      <ul>
        <li><strong>FlashSR 48 кГц апскейлер</strong> — піднімає звук Holos до чітких 48 кГц.</li>
        <li><strong>Динамічні емоції</strong> — підлаштовує темп і паузи під настрій абзацу.</li>
        <li><strong>Контекстні наголоси (омографи)</strong> — допомагає правильно наголошувати слова за змістом речення.</li>
        <li><strong>Підсвічування TTS</strong> — вибір деталізації (слово 1:1, речення чи абзац), стилю та кольору маркера.</li>
      </ul>
    </td>
  </tr>
  <tr>
    <td width="270" valign="top">
      <img src="docs/screenshots/custom-stress.webp" alt="Словник власних наголосів" width="260" />
    </td>
    <td valign="top">
      <h4>Власні наголоси для імен і термінів</h4>
      <p>У читалку вже вбудовано словник на 2,88 млн українських словоформ і нейроакцентор. А якщо в ранобе трапиться вигадане імʼя, навичка чи топонім, достатньо додати один рядок у власний словник:</p>
      <ul>
        <li>Постав <code>+</code> після наголошеної голосної (наприклад, <code>Ка+ел</code>, <code>За+мок</code>).</li>
        <li>Або задай повну заміну слова чи фрази (наприклад, <code>Сяо Янь=Ся+о Янь</code>).</li>
      </ul>
      <p>Нижче є перевірка вимови: вводиш фразу, бачиш наголоси й IPA-транскрипцію і одразу чуєш результат.</p>
    </td>
  </tr>
</table>

---

## Озвучення через домашній ПК

Якщо вдома є ПК на Linux, міні-ПК або домашній сервер, можна підключити **[HolosReaderServer](https://github.com/smyhlin/HolosReaderServer)** — нативний сервер на C++20 та ONNX Runtime (без Python):

- Запускає **HolosTTS** (FP32 streaming, 24 кГц) та **Supertonic 3** (44,1 кГц) на залізі компʼютера.
- Автоматично знаходиться в локальній Wi-Fi мережі (DNS-SD) або працює віддалено через HTTPS.
- Вміє як стрімити звук на телефон у реальному часі, так і рендерити цілі розділи в **Офлайн-аудіо розділу** для прослуховування без інтернету.

---

## Завантаження та встановлення

Актуальний APK лежить у **[GitHub Releases](https://github.com/smyhlin/HolosReader/releases/latest)** (Android 10+ / API 29–35):

- **`HolosReader-v6.0.0-arm64-v8a.apk`** (~40 МБ) — рекомендований варіант для майже всіх сучасних 64-бітних смартфонів.
- **`HolosReader-v6.0.0-universal.apk`** (~141 МБ) — універсальна збірка (ARM64, ARMv7, x86_64) для старіших пристроїв або емуляторів.

Контрольні суми доступні у файлі `SHA256SUMS` на сторінці релізу. Нові версії можна встановлювати прямо з додатка через **Про програму → Перевірити оновлення** без входу в акаунти.

---

## Документація та збірка з коду

- [Посібник користувача (UK)](docs/USER_GUIDE.uk.md) · [User Guide (EN)](docs/USER_GUIDE.md)
- [Часті запитання (UK)](docs/FAQ.uk.md) · [FAQ (EN)](docs/FAQ.md)
- [ONNX-моделі та модулі](docs/ONNX_MODELS_AND_ADDONS.md) · [Вебімпорт і стрічки](docs/WEB_IMPORT.md) · [Архітектура](docs/ARCHITECTURE.md)
- [Як долучитися](CONTRIBUTING.md) · [Ліцензія MIT](LICENSE)

```bash
git clone https://github.com/smyhlin/HolosReader.git
cd HolosReader
./gradlew assembleDebug
```
