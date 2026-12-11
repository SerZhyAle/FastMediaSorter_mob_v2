---
page_id: network.cloud-dropbox-onedrive
title: Dropbox і OneDrive
nav_title: Dropbox і OneDrive
description: Вхід у Dropbox та OneDrive і додавання їхніх папок як ресурсів, що повідомляє застосунок, якщо вхід скасовано чи з'єднання обірвалось, і де шукати, коли обліковий запис Microsoft потрібно ввести знову після нового телефону.
category: Мережа й хмара
category_slug: network
ticket: S2950
availability_note: Standard, noLegal, Photos, Legacy і VR - без Lite. Потрібен обліковий запис Dropbox і/або Microsoft.
recipe_number: "06"
canonical_url: documentation/network/cloud-dropbox-onedrive-uk.html
why: |
  Робочі файли живуть в OneDrive, особисті фото резервуються в Dropbox, і вам зручніше переглядати обидва прямо в Fast Media Sorter & Organizer, ніж тримати ще два застосунки. Увійдіть в один із них або в обидва - і їхні папки опиняться у списку ресурсів поруч з усім іншим.
ingredients:
  - "Fast Media Sorter & Organizer у [редакції](term:edition) Standard, noLegal, Photos, Legacy або VR - без Lite. Див. [Шість редакцій](page:flavors.overview-and-comparison)."
  - "Обліковий запис [Dropbox](term:dropbox), обліковий запис Microsoft для [OneDrive](term:onedrive), або обидва."
steps:
  - number: 1
    id: dropbox
    title: Додайте папку Dropbox
    text: |
      У списку ресурсів торкніться **Додати**, потім **Хмарне сховище**, і оберіть **Dropbox** на екрані **Виберіть хмарний сервіс**. Відкриється власне вікно входу Dropbox; підтвердьте його там, і застосунок покаже «Вхід виконано: » з вашим обліковим записом. Далі відкриється вибір папки - власний, від Dropbox - щоб ви могли обрати папку для додавання.

      Кожна папка стає власним [ресурсом](term:resource) у списку ресурсів. Торкніться **Dropbox** ще раз пізніше, коли вхід уже виконано, і діалог запропонує **Вибрати папку**, щоб додати ще одну, або **Вийти**, щоб завершити сеанс; **Скасувати** просто закриває вікно.
    figure_exempt: vendor-ui
    figure_exempt_reason: "Dropbox OAuth sign-in authorization page in external browser/WebView (third-party vendor UI)"
  - number: 2
    id: onedrive
    title: Додайте папку OneDrive
    text: |
      Торкніться **Додати**, потім **Хмарне сховище**, і оберіть **OneDrive**. Відкриється вікно входу Microsoft; підтвердьте його, і застосунок покаже «Вхід виконано: » з вашим обліковим записом. Торкніться **Вибрати папку** і оберіть потрібну папку OneDrive - вона відкриється як власний ресурс, точно так само, як папка Dropbox чи Google Диска.

      Той самий діалог для вже виконаного входу з'являється, якщо торкнутися **OneDrive** знову: **Вибрати папку** для ще однієї, **Вийти**, щоб завершити сеанс.
    image_bookmark:
      shot_id: network.cloud-onedrive-select-folder
      device_profile: phone
      screen_state: onedrive-select-folder-picker
      alt: Екран Вибрати папку для OneDrive, показано дерево папок облікового запису з виходом, одна папка виділена
      caption: "Оберіть папку OneDrive, яку хочете бачити в застосунку."
      title: "Скріншот: вибір папки OneDrive"
      desc: Додавання ресурсу, Хмарне сховище, обрано й авторизовано OneDrive, відкрито екран Вибрати папку з деревом папок, одна підпапка виділена.
  - number: 3
    id: sign-in-problems
    title: Що каже застосунок, коли вхід не вдається
    text: |
      Закрийте вікно входу, не завершивши його, і застосунок скаже «Авторизація Dropbox скасована» або «Авторизація OneDrive скасована» - нічого не додається, і можна просто спробувати ще раз. Вхід, що провалюється одразу, повідомляється як «Помилка входу в Dropbox» або «Помилка входу в OneDrive», а не голою помилкою, а якщо вже додана папка перестає відповідати, застосунок називає її: «Помилка підключення: » із причиною.
    image_bookmark:
      shot_id: network.cloud-dropbox-onedrive-sign-in-problems
      device_profile: phone
      screen_state: network-cloud-dropbox-onedrive-sign-in-problems
      alt: "Екран Fast Media Sorter & Organizer: Що каже застосунок, коли вхід не вдається"
      caption: "Що каже застосунок, коли вхід не вдається."
      title: "Знімок екрана: Що каже застосунок, коли вхід не вдається"
      desc: "Інтерфейс застосунку для кроку: Що каже застосунок, коли вхід не вдається (phone)."
outcome: |
  Папки Dropbox і OneDrive опиняються у списку ресурсів поруч із локальними та Google Диском, вхід і вихід працюють однаково просто для обох, а скасований чи невдалий вхід каже про це прямо, замість того щоб лишати вас гадати.
tips:
  - "**Перейшли на новий телефон?** OneDrive тримає свій вхід у місці, яке застосунок не може перенести автоматично, тож там доведеться увійти в OneDrive ще раз - див. нотатки про новий телефон у [Додаванні мережевих папок і хмарних сховищ як джерел](page:storage.network-and-cloud-sources)."
  - "**Шукаєте Google Диск?** У нього власна сторінка, із прив'язкою облікового запису й чергою передачі між пристроями, що на ній тримається - див. [Інтеграцію з Google Диском](page:network.cloud-google-drive)."
  - "**Додавання мережевих папок і хмарних сховищ загалом** описано з самого початку в [Додаванні мережевих папок і хмарних сховищ як джерел](page:storage.network-and-cloud-sources)."
  - "**Потрібна спільна «скринька» для всіх власних пристроїв?** [Портал обміну медіа](../../docs/media-exchange-portal/clouds-uk.html) показує, як Google Drive, Dropbox і OneDrive співвідносяться з іншими способами переносити медіа між пристроями."
next_recipes:
  - title: Інтеграція з Google Диском
    url: page:network.cloud-google-drive
    badge: Мережа
    badge_type: docs
    description: Увійдіть у Google Диск, а також резервне копіювання налаштувань і чергу між пристроями, які це відкриває.
  - title: Додавання мережевих папок і хмарних сховищ як джерел
    url: page:storage.network-and-cloud-sources
    badge: Сховище
    badge_type: other
    description: Огляд усіх типів місць, які можна додати як ресурс.
  - title: Резервне копіювання налаштувань і синхронізація пристроїв
    url: page:settings.backup-and-device-sync
    badge: Налаштування
    badge_type: docs
    description: Повна картина резервного копіювання й відновлення ваших налаштувань і ресурсів.
---

<sub class="doc-stamp">26.10.10 14:45</sub>

Увійдіть у Dropbox та OneDrive, щоб додати їхні папки як ресурси поруч із локальними та Google Диском, із однаково простим входом, виходом і зрозумілими повідомленнями про помилки для обох [хмарних сервісів](term:cloud-provider).
