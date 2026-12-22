# UI screenshots

Every state of the docs/08 UI, in light and dark. They were taken by `tools/device_test.py --ui-shots` on the Android 14 emulator of the CI `device` job (label `device-test-ui`), GitHub Actions run 50679975201 on commit `deb71b4`, 2026-12-20, and scaled to 432 px wide. Nothing here was taken on a phone.

**These pictures are older than the current look.** Since 2026-12-22 the first run has five cards with a new design and a model download, and the collapsed bar is a glass pill (docs/DEVIATIONS.md, items 86–90). A run with the label `device-test-ui` takes them again.

The emulator has system animations off; for the finger pictures the tour switches them on at a slow scale so a tap can be caught mid-way. The script takes the pictures one after another while it drives the app, so the bar's status line in a picture is whatever the agent had just done ("Going back…", "Tapping…"), and the finger's dot rests where the last action left it.

| State | Light | Dark | What it shows |
|---|---|---|---|
| Home | <img src="light-01-home.jpg" width="216"> | <img src="dark-01-home.jpg" width="216"> | Start or Stop, the connections, the last tasks. |
| Settings, top | <img src="light-02-settings.jpg" width="216"> | <img src="dark-02-settings.jpg" width="216"> | Custom instructions, action speed, executor, reply style, accent colour. |
| Settings, middle | <img src="light-03-settings-2.jpg" width="216"> | <img src="dark-03-settings-2.jpg" width="216"> | The picture was taken while the agent scrolled the list, so the finger's dot is in it. |
| Settings, bottom | <img src="light-04-settings-3.jpg" width="216"> | <img src="dark-04-settings-3.jpg" width="216"> | Control, memory, blocked apps, developer options. |
| Developer | <img src="light-05-developer.jpg" width="216"> | <img src="dark-05-developer.jpg" width="216"> | The M1 main screen with every control it had. |
| First run, card 1 | <img src="light-06-onboarding-1.jpg" width="216"> | <img src="dark-06-onboarding-1.jpg" width="216"> | What Freefall does. |
| First run, card 2 | <img src="light-07-onboarding-2.jpg" width="216"> | <img src="dark-07-onboarding-2.jpg" width="216"> | The accessibility service, here already switched on. |
| First run, card 3 | <img src="light-08-onboarding-3.jpg" width="216"> | <img src="dark-08-onboarding-3.jpg" width="216"> | The microphone (optional). |
| First run, card 4 | <img src="light-09-onboarding-4.jpg" width="216"> | <img src="dark-09-onboarding-4.jpg" width="216"> | The notification with Stop and Close. |
| Bar, collapsed | <img src="light-10-bar-collapsed.jpg" width="216"> | <img src="dark-10-bar-collapsed.jpg" width="216"> | Status dot, status line, Stop. |
| Bar, expanded with a reply | <img src="light-11-bar-expanded-reply.jpg" width="216"> | <img src="dark-11-bar-expanded-reply.jpg" width="216"> | `status` on the top line, `say` under it, the field, the mic and Send. |
| Bar with a notice | <img src="light-12-bar-notice.jpg" width="216"> | <img src="dark-12-bar-notice.jpg" width="216"> | `notice` shows above the reply and goes away by itself. |
| Bar, listening | <img src="light-13-bar-listening.jpg" width="216"> | <img src="dark-13-bar-listening.jpg" width="216"> | The mic button's waveform. Nothing is recorded yet (DEVIATIONS item 60). |
| Bar, menu | <img src="light-14-bar-menu.jpg" width="216"> | <img src="dark-14-bar-menu.jpg" width="216"> | Long press on the capsule: Settings and Close Freefall. |
| Finger, long press | <img src="light-15-finger-long-press.jpg" width="216"> | <img src="dark-15-finger-long-press.jpg" width="216"> | The ring fills while the press is held. |
| Finger, tap | <img src="light-16-finger-tap.jpg" width="216"> | <img src="dark-16-finger-tap.jpg" width="216"> | The dot on the row it taps. |
| Finger, back | <img src="light-17-finger-back.jpg" width="216"> | <img src="dark-17-finger-back.jpg" width="216"> | The bar says "Going back…"; the back gesture has no place on the screen, so the dot stays where it was. |
| Finger, swipe or scroll | <img src="light-18-finger-swipe.jpg" width="216"> | <img src="dark-18-finger-swipe.jpg" width="216"> | The dot travels with a short trail. |
| Finger, home | <img src="light-19-finger-home.jpg" width="216"> | <img src="dark-19-finger-home.jpg" width="216"> | Home. The dark picture caught the system's own animation mid-way; in the light one the screen had not moved yet. |
| Finger, open app | <img src="light-20-finger-open-app.jpg" width="216"> | <img src="dark-20-finger-open-app.jpg" width="216"> | A chip with the app's icon and name under the bar. |
| Drawings | <img src="light-21-drawings.jpg" width="216"> | <img src="dark-21-drawings.jpg" width="216"> | `draw` with a path, a note, a circle around a row, an arrow and a pointer, each with its X. |
| Bar, paused | <img src="light-22-bar-paused.jpg" width="216"> | <img src="dark-22-bar-paused.jpg" width="216"> | After a touch: "Paused – you're in control", Stop and Resume. |
| Bar, stopped | <img src="light-23-bar-stopped.jpg" width="216"> | <img src="dark-23-bar-stopped.jpg" width="216"> | After Stop: the session stays, Start runs the agent again. |
| Notification | <img src="light-24-notification.jpg" width="216"> | <img src="dark-24-notification.jpg" width="216"> | The session's notification with Stop and Close. |
| Quick Settings | <img src="light-25-quick-settings.jpg" width="216"> | <img src="dark-25-quick-settings.jpg" width="216"> | The Freefall tile is the first tile in the dark picture; the light one was taken on another page of the panel, where it does not show. |
| Review sheet | <img src="light-26-review-sheet.jpg" width="216"> | <img src="dark-26-review-sheet.jpg" width="216"> | Before a risky tap: what it is about to press, a countdown, Cancel and Do it. |

## Typing in the bar

Taken during the typing check of the same run (light only): the bar's field has the keyboard, the app under it is untouched.

<img src="light-27-bar-typing.jpg" width="216">

## Not in the pictures

- A screen recording. The finger's movement is only visible as single frames here.
- The confirm sheet for a typed text or a purchase; the sheet shown is the one for a button called "Send".
- Anything on Android 16 or on the realme X2 Pro: the pictures are from the emulator's stock Android 14.
