# Book Scanner (Android, Kotlin)

You point your phone at a book, and the app reads each page and adds the text to a Word (.docx) file for you.

- It captures by itself: when you turn a page and hold the phone still for about 0.8 s, it takes the photo, flashes white and vibrates.
- It handles one page or a full open book. A two-page spread is split into the left page, then the right page.
- The text recognition runs on the phone, offline and free, using Google ML Kit's bundled Latin model (č, š, ž, ć, đ work).
- It cleans the text: plain text only, paragraph breaks kept, "poli-\ntika" joined into "politika", repeated headers and footers removed, and the page number removed from the text.
- Every page goes into one continuous Word document, with a small grey label above each page like this: `— 12 —`
- The file is saved to **Downloads/BookScanner/`<name> <date>`.docx** and rewritten after every page. You can open or share it at any time.
- You can continue adding pages to an older document later.

---

## Part 1: Build the APK with GitHub (no Android Studio needed)

GitHub's free build servers compile the app and give you a download link for your phone.
You need a computer (Windows or Mac) for the upload step, and about 15 minutes.

### 1. Make a GitHub account
Go to https://github.com/signup and create a free account.

### 2. Create an empty repository
1. Go to https://github.com/new
2. For **Repository name**, type `BookScanner`
3. Choose **Private** (only you can see it) or Public. Both work.
4. Do **not** tick "Add a README". Leave everything else as it is.
5. Click **Create repository**.

### 3. Upload the project
1. Unzip `BookScanner.zip` on your computer. You get a folder called `BookScanner`.
2. On the new repository page, click the link **"uploading an existing file"**.
3. Open the `BookScanner` folder, select **everything inside it** (`app`, `gradle`, `.github`, `gradlew`, `build.gradle.kts` and so on), and drag it all into the browser window.
   - **Important:** the `.github` folder starts with a dot, so it can be hidden.
     - **Windows:** in File Explorer, go to View → Show → Hidden items.
     - **Mac:** in Finder, press `Cmd + Shift + .`
4. Wait until all files are listed, then click **Commit changes**.

> **If the `.github` folder did not upload** (the Actions tab says there are no workflows):
> click **Add file → Create new file**, type the name `.github/workflows/build-apk.yml`
> (the slashes create the folders), paste in the contents of that file from the zip,
> and click **Commit changes**.

### 4. Let GitHub build the app
1. Click the **Actions** tab at the top of your repository.
   If GitHub asks, click **"I understand my workflows, go ahead and enable them"**.
2. You'll see a run called **Build APK** with a yellow dot (running). It takes about 5 to 10 minutes.
   - If no run started, click **Build APK** on the left, then **Run workflow → Run workflow**.
3. When the dot turns into a green check mark, the APK is ready.
   - If it's a red X, open the run, click the failed step, and copy the red error lines. Send them to me and I'll fix the code.

### 5. Download the APK on your Samsung
1. On your phone, open your repository in Chrome (log in to GitHub).
2. Tap **Releases** (on the right side, or scroll down), then the newest **Book Scanner build N**.
3. Tap **BookScanner.apk** to download it.

(It's also under Actions → the run → Artifacts, but that's a .zip file, so Releases is easier on a phone.)

---

## Part 2: Allow the install on the Galaxy S24+

1. Open **My Files → Downloads** (or the Chrome download notification) and tap **BookScanner.apk**.
2. Samsung says *"For your security, your phone is not allowed to install unknown apps from this source"*.
   Tap **Settings**, turn on **Allow from this source**, then go back.
3. If you see **"Auto Blocker is blocking this app"** (One UI 6 and newer):
   go to **Settings → Security and privacy → Auto Blocker**, turn it **off**, install the app,
   and then you can turn Auto Blocker back on. The installed app keeps working.
4. Tap **Install**. If Google Play Protect warns about an "unknown app", tap
   **More details → Install anyway**. It warns because the app isn't from the Play Store.
5. Open **Book Scanner** and allow the **camera** permission.

**Updating later:** every build is signed with the same key (`app/bookscanner.keystore`), so a newer APK
installs on top of the old one and keeps your scanned books.

---

## Part 3 (optional): Build with Android Studio instead

1. Install Android Studio from https://developer.android.com/studio
2. **File → Open**, then pick the `BookScanner` folder. Wait for "Gradle sync" to finish (the first time takes a while).
   If Studio offers to upgrade the Android Gradle Plugin, you can say **No** (or yes, both are fine).
3. To install straight to your phone:
   - Turn on developer options: **Settings → About phone → Software information**, then tap **Build number** 7 times.
   - Go to **Settings → Developer options** and turn on **USB debugging**.
   - Plug the phone in with USB, accept the prompt on the phone, choose your phone at the top of Android Studio, and press the green ▶ Run.
4. Or build a file: **Build → Build App Bundle(s) / APK(s) → Build APK(s)**. The APK ends up in `app/build/outputs/apk/`.

---

## How to use it

1. **Start screen:** type the book name (for example `Na klancu`). The file name preview shows
   `Na klancu 2026-11-29.docx`. Tap **Start scanning**.
2. **Scanning screen:**
   - Hold the phone about 30 to 40 cm above the book so the whole page (or both pages) is visible.
   - Hold still. The bar fills up, then there's a flash and a vibration, and the page is captured.
   - Turn the page. The app waits for the page-turn movement, then for you to hold still again, then captures the next page.
     Holding still on the same page never captures it twice (and an exact repeat is also skipped after OCR).
   - **Undo** removes the last page from the document. Show that page again to rescan it.
   - **Snap** captures right now, by hand, if auto capture is struggling.
   - **Pause** stops auto capture while you move the book around.
   - **Light** turns the phone's torch on and off.
   - The thumbnail in the bottom-left corner shows the last page that was added, with its page label.
3. **Finish:** waits until every page has been read, saves the document, and offers **Open** or **Share**.
4. **Continue later:** on the start screen, tap the book in the list, then **Continue scanning**.
   The same tap gives you **Open in Word**, **Share** and **Delete**.

Tips: use even light without strong shadows, keep the pages flat, and fill the frame with the book.

### Page numbers
The app reads the printed number from the top or bottom of each page. If it can't be read, or it doesn't fit
(an OCR mistake), it uses the previous page number + 1. If the first pages have no number, they're numbered backwards
from the first page number it can read.

---

## Project layout (for the curious)

| File | What it does |
|---|---|
| `camera/PageTurnDetector.kt` | Auto-capture logic: page turn → steady for 0.8 s → capture → wait for the next turn |
| `camera/LumaGrid.kt` | Shrinks each camera frame to a 40×30 brightness grid for motion detection |
| `ocr/OcrEngine.kt` | ML Kit OCR, rotation fallback, two-page split |
| `ocr/SpreadSplitter.kt` | Finds the gutter between two pages |
| `text/TextCleaner.kt` | Headers/footers, page numbers, paragraphs, hyphen joining, page labels |
| `doc/DocxWriter.kt` | Writes the .docx (no library), with the grey `— N —` labels |
| `store/ProjectStore.kt` | Saves books on the phone and writes the file to Downloads/BookScanner |
| `ScanActivity.kt`, `MainActivity.kt` | The two screens |

**Tuning auto capture:** in `PageTurnDetector.kt`, `steadyMillis = 800` is how long you must hold still.
`steadyThreshold` is how still counts as "still" (raise it if your hand shakes and nothing gets captured).
`motionThreshold` is how big a change counts as a page turn.
