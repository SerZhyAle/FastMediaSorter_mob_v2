---
page_id: programs.storage-and-media-statistics
title: How to Check Storage Space and Media Statistics
description: A short recipe for reading free and used storage on your device, seeing which kinds of files you work with, and finding the files worth deleting.
category: "Programs, Statistics and Diagnostics"
category_slug: programs
ticket: S2961
availability: all
availability_note: All editions; the cleanup tools of step 4 are not in every edition - the linked page lists them
recipe_number: "03"
canonical_url: documentation/sample-program-recipe.html
noindex: true
ingredients:
  - "Fast Media Sorter & Organizer in any [edition](term:edition)."
  - "For step 3: **Statistics collection** switched on - it is on after installation."
  - "For step 4: a [resource](term:resource) you can write to."
steps:
  - number: 1
    id: step-1
    title: Open System information
    text: |
      Open **[Settings](term:settings)**, the **General** tab, and tap **About system**. The report opens in a window.

      To keep it closer, switch on **System information** in **Settings**, the **Management** tab, **Additional programs and scenarios**. It then appears in the programs menu and opens as a full screen.
  - number: 2
    id: step-2
    title: Read the Storage section
    text: |
      Find **Storage** in the report; on the full screen, tap its title to unfold it. It lists:

      - **Total** and **Available** - the size of the device's shared storage and the free room on it;
      - **Used** - the occupied space and its share in percent;
      - **Data partition** - the free and total space of the partition that holds apps and their data;
      - **Storage volumes** - the internal storage and any memory card or USB drive, with the state of each;
      - **File encryption** - how the device protects its files.

      The figures describe the device as a whole. The report does not split them by file type or folder.
  - number: 3
    id: step-3
    title: See which kinds of files you work with
    text: |
      Open **Settings**, the **General** tab, and tap **Statistics** - the row is there while **Statistics collection** is on. The **By type** bar splits the files you worked with into **Images**, **Video**, **Audio**, **Documents** and **Other**, each with its share in percent and its count. The **Freed space** card adds up the space your deletions gave back.

      These numbers count your activity in the app. They do not measure how much room each kind of file takes on the device - see [Usage statistics](page:programs.usage-statistics).
  - number: 4
    id: step-4
    title: Find files worth deleting
    text: |
      Open a resource in the [file browser](term:file-browser), then its [three-dots menu](term:three-dots-menu). **Find Duplicates** looks for identical files, and **Delete by Size..** removes the files above or below a size you set, after you confirm. [Freeing space](page:storage.cleaning-up-space) walks through both and lists the editions that have them.
outcome: |
  You know how much room is left on the device, which kinds of files you handle most, and where to start cleaning up.
next_recipes:
  - title: Freeing space
    url: page:storage.cleaning-up-space
    badge: Storage
    badge_type: other
    description: Find duplicates and large files and free space on the phone.
  - title: Usage statistics
    url: page:programs.usage-statistics
    badge: Programs
    badge_type: docs
    description: Read every counter on the Statistics screen.
  - title: System information and the debug log
    url: page:programs.device-diagnostics-and-logs
    badge: Programs
    badge_type: docs
    description: The full report about your device and the app.
---

<sub class="doc-stamp">26.12.01 11:54</sub>

Check how much storage is free on your device, see which kinds of files you work with, and find the files worth deleting.
