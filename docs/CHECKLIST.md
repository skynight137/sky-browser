# Sky feature checklist

Shipped behaviour, synced per feature PR (README + docs + Settings text
+ this list move together). Dev prerelease only until Xi calls a
Latest release.

- [x] **Open links in external apps toggle** (Settings → Browser →
  Downloads & External Tools, default ON): ON = tel:/mailto:/market:/
  intent:// and app-scheme links open in their app immediately (the
  historical behaviour). OFF = the link is held in Sky's prompt first
  (Open external app / Open in Sky via the intent fallback / Copy
  link / Stay in Sky); nothing leaves Sky until the user chooses.
  The long-press "Open in external app" action is held the same way.
  Plain http(s) navigation is never held.
