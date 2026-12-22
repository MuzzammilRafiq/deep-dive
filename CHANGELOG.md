# Changelog

Notable changes to deep-dive, and to OpenPhoneUse before the fork, are listed here, newest first. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/). The Android package id is `com.deep.dive`.

## [Unreleased]

- The new DD icon and deep-dive name ship under `com.deep.dive`. Android installs it alongside earlier builds. Sign in again and grant permissions to the new app.

- deep-dive asks before it pays, deletes something for good, or sends a message, mail or post, in both modes. The question shows the message that goes out, and you answer with a tap or a plain yes or no. Before, all of these went ahead by themselves. What can be undone (moving to the trash, taking something out of a cart) does not ask. **Ask before sending** in Settings turns it off for messages only.
- Delegate mode takes one task after another: ask for the next while one runs and it waits in line. The call screen lists what is next, with a cross to take it out, and the bubble shows how many. Each result comes as a notification when the call is not on screen. **Stop all** ends everything, and so does hanging up; when the connection is lost for good, the tasks in line still get done. Before, a second task was mixed into the first.
- A simpler look. Before a call there is one thing to tap; during one, the conversation gets the whole screen, and steps are quiet lines under what you asked, folded when there are many. Direct or Delegate is one small label, with what each does behind it.
- **Stop** ends what deep-dive is doing on the phone without ending the call, on the call screen and in the bubble. Gemini is told, takes no further step for that request, and does not pick it up again after a reconnect.
- When deep-dive needs an answer while another app is open, the bubble turns into the question, with its answers as buttons. Before, nothing showed there during a call. A question's options are buttons on the call screen too.
- The bubble is one plain dark shape with a single microphone: tap it for the buttons, tap again to mute.
- Over other apps, a reply is readable: the whole text (up to eight lines) in larger type, for as long as it takes to read. Before, two short lines for 3.5 seconds. The steps in between no longer pop up there.
- The home screen says so when phone control (the accessibility service) is off, and opens the setting.
- Settings starts with what calls need. The Live voice choice is gone, as replies are shown as text and it could not be heard.
- A Live call survives a broken connection, such as going from Wi-Fi to mobile data: it connects again by itself, up to five times, and goes on with what you had asked, without repeating steps already done. Before, the call ended.
- A muted call no longer ends after two minutes, and muting right after a sentence no longer cuts off its end.
- In Direct mode Gemini waits for each step's result before it goes on, which newer Live models no longer do unless told to.
- In Direct mode, tapping a listed button by position takes one screenshot less.
- Less work on screen during a call: your voice level no longer redraws the call screen and the bubble.
- The log shows the tokens a Live call uses, warns above 50K a minute, and trims Direct screen trees and background refreshes above 45K a minute to stay below the 65K free-tier ceiling.
- Opening an app by name no longer waits for the names of all installed apps to be read again when the last time was over a minute ago. The list is kept until an app or the language changes, and is read ahead when a call starts.
- Two screenshots in a row follow each other sooner: Android's pause between them is counted from the request, not from when the picture arrived.
- Less battery during a call: the frame around the screen stops drawing between two tasks, and it, the bubble and the panel's dot no longer keep the display at 120 Hz while a task runs or you talk.
- One slow moment of the GPU no longer leaves every later screenshot on the slow path until the app restarts; it is tried again after 30 seconds. Its buffers, and the bubble's old views, are freed when a call ends.
- On slow networks, queued microphone audio is capped at 192 KB (~4 s instead of ~11.5 s) so screenshots and tool results are not stuck behind stale audio.
- deep-dive is now Gemini Live plus Settings. Removed: the chat screen and result cards, routines and reminders, home-screen widgets, nudges, notification analysis, Today and the daily summary, Google and MCP connectors, the side-button assistant, dictation, foldable layouts, and Arabic. What those features stored on the phone, including connector sign-ins, is deleted on upgrade; conversations and memories stay.
- Adding a calendar event and making an album now ask through the same approval as alarms, instead of a button on a chat card.
- **Phone permissions** in Settings also lists Location, Calendar and Photos.

- A verbose log of everything the app does, to find out what went wrong: every tap (yours and the agent's), each step with its screenshots and the touch drawn on them, what the model was sent and answered, every request with its errors, live calls, and why an action was refused or failed. Crashes and the reason the app ended last time are in it too. Turn it on under **Settings → Logs** (on already in debug builds), and read it, save it to Downloads as a zip, share or delete it there. It stays on the phone until you share it; tokens and keys are masked.

- In a Live call in Direct mode, taps, scrolls and Back work on screens that never hold still (an autoplaying ad, a playing video, a game). Before, anything that moved anywhere on the screen stopped the action. Now a tap only needs its own button, or its own spot, to be as it was, and a scroll or Back only needs the same app in front.
- During a Live call the phone's media sound is muted while the microphone listens, so the assistant no longer takes a video's voice for yours. Mute the call's microphone to hear the sound again; it also comes back when the call ends. Sound in headphones stays on.
- A screen that keeps changing while it is read, such as a video with captions, no longer comes back as "Screen capture failed".
- Ending a Live call also stops the task it started, and the touchscreen is yours again at once. Before, the task ran on with your touches blocked and no **Stop** button. If the connection drops by itself the task goes on, and its panel with **Stop** appears.
- In a Delegate mode call, something you say once is handed to the agent once. Gemini could repeat it many times, so one "again" scrolled three times.
- In a Direct mode call, when you start to talk the assistant gets the screen as it is now, if it changed since its last step. So "explain this picture" is about the picture you opened yourself. And when it only says "Typing…" or "Searching…" without doing it, the app tells it to go on.
- In a Direct mode call you get the touchscreen back as soon as the assistant has answered, instead of 8 seconds later. The call also sends far fewer repeated screens, and no status bar icons.

- OpenCode Go and Zen work as an **Other (OpenAI-compatible)** server. A chat request now carries the per-conversation `x-opencode-session` header those gateways require, so it answers instead of failing with `400 MissingSessionID`.
- Tap the search summary under an answer to see the queries and cited pages. Searches with the same queries share a heading. Pages already listed on a results card stay on the card. When there are no other citations, the summary shows just the search count and opens the queries if available. When the sheet lists pages, the source count includes all distinct citations in the answer. Pages without a matching search appear under "Sources cited". (#36)
- Source links on results cards now open even when the address starts with uppercase `HTTPS://`. A link without a title shows its site name.
- Choose which tiles appear on Today and where they sit. Hold and drag a tile to move it, or drag a corner to resize it. Other tiles shift to make room. In the editor, TalkBack move actions and Alt + arrow keys can swap tiles even on a full board. Today remembers your layout between launches. (#47)
- Tap an action in a live or saved chat to see what the phone did. When OpenPhoneUse couldn't confirm the outcome it says so, and the assistant's own sentence about the following screen can appear below, marked "The assistant saw:". Link steps can name the intended action in plain language and show the destination's host. Volume steps name the control and show the level the phone reported. Each plan update appears where it happened among the steps. Expand it to see the checklist recorded at that point. (#36)
- In an answer that used web search, a source reference the model put in the middle of a line, for example between two sentences, no longer leaves a double space.
- Routes: a task that worked is saved as a route the next run can replay in one step, so a request done before (for example searching an app for articles about something) skips most model calls. Each step is found by its label on screen, and what you typed is kept as a blank to fill, never saved. A replay that gets stuck hands over to the agent, which finishes the task and learns the way again; a route that fails twice in a row is dropped. Routes are kept with the app tips, under the same memory switch, and never include steps that pay, send, delete or change settings.
- A route is no longer saved, or replayed, when two buttons on the screen differ only in spacing or capitals (for example "Ann A" and "Anna"). Before, the replay could tap the wrong one and report it as done. (#63)
- Routines with a time window no longer disappear after the phone's language changes to one with its own digits, such as Arabic. The time is now saved in plain digits, and routines saved the old way are read again. (#62)

- The agent no longer goes round in circles. When the same step on the same screen leads back to the same screen, the next result says so, and a third try is not run: the agent has to do something different, ask you, or stop. For example, tapping the home screen's page indicator back and forth while tidying folders.
- A tap the app reports as done but that changes nothing is touched once more for real, and a step that leaves the screen exactly as it was says "no visible change", so the agent stops repeating it. A step that only changes a number, like a quantity going up, counts as a change.
- The agent opens an app fresh only the first time in a task, checks results on the screen it is on instead of leaving and reopening, and asks when the screen cannot show which item you meant.

- The default model is GPT-6.2 Sol, in place of GPT-6.1 Terra, for the ChatGPT plan and an OpenAI API key. A model you picked yourself stays as it is; with **Auto**, the app moves to GPT-6.2 Sol.

- More AI providers under **Other (OpenAI-compatible)**: Cerebras, Fireworks, Kimi, Z.ai (GLM), Qwen, MiniMax, Hugging Face, NVIDIA, SambaNova, DeepInfra, Nebius, SiliconFlow, Cohere, Upstage and CLOVA Studio online, and vLLM, llama.cpp and Jan on the phone. Settings shows online services and servers on the phone as two groups.
- A server that refuses the usage request in the stream (CLOVA Studio, SambaNova) is asked again without it instead of failing.
- With Kimi, MiniMax and DeepSeek's thinking models, the model's reasoning goes back with its tool calls, which those servers require to continue a task.
- The send confirmation shows the whole message with its line breaks. Before, it cut the text after 60 characters, so a long message could not be checked before it went out. A message over 2,000 characters says how much more there is. (#39)
- The panel shown while the agent works can be folded to one line with the status and **Stop** (the arrow next to Stop), so the app underneath stays visible, in landscape above all. Tap the line to open it again. A confirmation or a question opens it by itself. (#18)
- Two benchmark tasks: setting a 5-minute timer (`set_timer`) and putting the media volume at half (`set_volume`). The graded suite now has 33 tasks. (#7, #8)
- With Ollama, a model that does not support thinking now answers instead of failing: the request is sent again without the reasoning setting. (#48)

## [0.0.10] - 2026-12-03

- The in-app microphone waits 6 seconds for your first word and through a pause, instead of stopping after a second or two. What you say before and after a pause becomes one message. Choose 3, 6 or 10 seconds under **Settings → Display and voice → Dictation wait time**. **Done** and **Cancel** end the wait at once. Where your words are sent without a tap (the voice sheet for the assistant, the tabletop voice button), the wait covers only the time before your first word, and the request goes out as soon as it did before. One tap keeps the microphone open for a minute at most. (#25)
- The microphone closes when the screen turns off while the voice sheet is listening, and when you leave the tabletop voice button while it is listening. Before, it stayed open until the speech service stopped by itself. (#25)

## [0.0.9] - 2026-12-02

- When Gemini, Grok or an OpenAI-compatible server refuses the API key, the message adds the server's own reason and the HTTP status, and says when no key was sent at all. The key is masked out of the reason. (#45)
- The default assistant shows its input and microphone as soon as the sheet opens. With “Talk right away” selected, the sheet listens at once when the phone is unlocked, microphone permission is granted and an in-app recognizer is available. Tap the text field to switch to typing; words already heard stay in the field. Turning the screen off stops the listening and keeps them the same way. “Ideas for this screen” stays the default. (#37)
- The microphone in the chat box works again after you have used the assistant's voice sheet. Before, it showed "No connection for voice input" on every tap until you sent a message or restarted the app. (#42)
- ChatGPT sign-in no longer fails when the phone blocks the app's network while the browser is in front. The app keeps trying for about 90 seconds, so returning to it finishes the sign-in. A network error now names its kind, and the browser page says to go back to the app. (#34)
- In a batch, the step right after a two-finger rotation or swipe checks screen capture again even when the screen looks unchanged, and a two-finger gesture makes one capture check before it starts instead of two.

## [0.0.8] - 2026-11-23

- Dictation in the floating panel fills its input so you can edit a follow-up before pressing Send. When the task ends, the chat keeps any unsent words from the panel. (#24, #23)
- Photos and files finish importing into the conversation where you attached them, even if you switch chats. (#24)
- The agent can adjust its finger spacing to rotate small objects, or swipe two fingers side by side to pan a canvas or tilt a 3D map. (#27, #26)
- When Android reports a failed display capture check, the agent withholds the screen and stops actions aimed at it, including in text-only mode and during a batch. A temporary failure prompts a fresh screen read. A failed retry on the same app produces a protection notice. (#31)
- **Enter a PIN during handoff.** A compact bar shows what the agent needs you to do and leaves room for the app’s keypad. Tap the instructions to read more, **Move** to uncover a control, or **Done, continue** when you finish. (#33, #32)
- **The app speaks English on phones not set to Korean.** Cards, routine messages, notification summaries, parcel and payment lines, permission notes, errors and the instructions sent to the model follow the app language. Before, many of them stayed in Korean. (#19, #20, #21, #22)
- **Voice input follows the device language by default.** Before, it always listened for Korean, so speech in other languages came out as Korean text. You can still pick a language under **Speak by voice**. (#35)
- **Notifications are understood by the model.** Payments, parcels and replies are read from notification text by your model instead of fixed patterns, which works across apps and languages and checks amounts against the original text. It runs in the background and is on by default. A first-run notice explains it, and **Analyze notification content** in Settings turns it off. Requests appear in Usage as Notification analysis.
- The routine card keeps the place line and map inside their space, the trash card no longer crashes on a very large count, and the notification digest uses the singular for one item.

## [0.0.7] - 2026-11-15

- **Any OpenAI-compatible server.** A new "Other" provider takes a base URL and an API key. Presets fill in OpenRouter, Groq, Mistral, Together, DeepSeek, Ollama and LM Studio, or you can enter any server that speaks Chat Completions, then pick a model from the list it offers. A local server may need no key. The model must support tool calling. Plain http works only for a server on the phone itself; anything else needs https.
- **Routines follow the app language.** The message a routine sends when it starts on its own used Korean for its fixed lines, so an English phone saw Korean at the start and end of the routine's conversation. Those lines now follow the app language.
- **Choose how soon a routine may run again.** Routines that start on a place, a notification, a device or a calendar event have a "Run again after" choice: every time, 5 minutes, 15 minutes, 1 hour or once a day. Before, it was always one hour. Running a routine by hand with "Run now" no longer starts the wait. A routine that starts on a notification or a device and calls the model still waits at least 5 minutes, so a busy app cannot start runs back to back.

## [0.0.6] - 2026-11-13

- **No texts, calls, call log or contacts permissions.** Galaxy phones refused to install the app as a suspected phishing app ("악성 앱으로 의심"), and those permissions next to accessibility are what phishing apps ask for. The APK now leaves them out. Calls, texts and contacts go through the phone's own Phone, Messages and Contacts apps on screen, and the `call`, `send_sms`, `sms_search`, `find_contact`, `recent_calls` and `add_contact` tools are offered only in a build that declares those permissions.

## [0.0.5] - 2026-11-13

- **An even smaller download.** The APK is about 6 MB. R8 now also shrinks the Anthropic SDK, using the rules the SDK ships for it; Claude requests, streamed replies, thinking and tool calls were checked on a shrunk build.

## [0.0.4] - 2026-11-12

- **A smaller download.** The APK is about 13 MB instead of 75 MB. Release builds are now shrunk with R8 and their code is stored compressed. Nothing changes in what the app does.

## [0.0.3] - 2026-11-11

- **The default model follows new releases.** The model sheet has an "Auto · always the newest" choice at the top. While it is on, the default moves to the highest-numbered model of the same family in your provider's own list (for example GPT-6.1 Terra to GPT-6.2 Terra), and the lighter model used for routine steps follows the same way. Tiers, previews and dated snapshots never replace one another. Picking a model by hand keeps it until you choose Auto again. With an OpenAI key, the list now shows only chat models.
- **Updated libraries.** Jetpack Compose, the Android Gradle Plugin 9.5, Kotlin 2.4.21, OkHttp 5 and the Anthropic SDK 3.6 are updated, and the app now compiles against Android 37. It still targets Android 36, so nothing changes in how it behaves on your phone.

## [0.0.2] - 2026-11-11

- **A calmer look.** The side-button sheet rises from the bottom with a plain shadow instead of a blue glow, shows three suggestions for the screen, and has one button that is the mic while the box is empty and send once you type. "Continue" is a text toggle at the top. The six home-screen widgets are redrawn, and the widget list now shows what each one looks like. Accents are down to one orange: the blue edge glow, purple memory and security cards, amber payment cards and green checks are gone. The other screens are unchanged.
- **The basics, done directly.** Calls, texts, alarms and timers no longer go through the screen. A new `call` tool calls a number or a contact by name. `send_sms` takes a name too and no longer shows a draft card before its confirmation. `set_alarm` takes repeat days, and a new `set_timer` starts a countdown. Each has its own confirmation card; a call, alarm or timer you asked for in your own message goes ahead without it, and so does a contact whose name and number you typed yourself. More direct tools: `flashlight`, `set_volume` (with ringer mode), `media_control`, `device_status`, `recent_calls` and `add_contact`. The app asks for the phone-call, call-log and write-contacts permissions when these are first used, and silent mode needs Do Not Disturb access. An alarm or timer the app could not check afterwards is reported as requested, not as set.
- **Tidying a large folder.** A new `move_files` tool moves every file matching a name pattern in one call, `list_dir` pages through long folders and counts what they hold by type, and the agent now sorts a folder by kind instead of asking for a scope. Before, a Download folder with hundreds of files ended in "please narrow it down". File steps also show plain words instead of tool names.
- **Back to the chat after a task.** A run that worked inside another app now returns to the chat when it ends, unless media is playing or a call is active. Before, a finished game, a filled form or a photo could leave you in that app.
- **What leaves the phone, stated correctly.** The READMEs and landing page now list what a task can send to the model provider and to OpenStreetMap, and the routine map credits OpenStreetMap.
- **Open-source licences in the app.** Settings → About lists every bundled library and its licence, generated at build time. The sign-in notice now says routines can use your plan in the background. The install notes explain the Google Play Protect warnings.

## [0.0.1] - 2026-11-04

First release.

- **Operates the phone like a person.** The agent reads each screen through Android's accessibility service, as an element list and a numbered screenshot, then taps, types, scrolls and moves between apps. It runs on the phone, with no PC, ADB or root.
- **Your choice of model.** Sign in with a ChatGPT plan, or use an OpenAI, Claude, Grok or Gemini API key. GPT-6.1 Terra with fast mode is the default.
- **Asks before it matters.** Money and security actions always ask first, and bulk or permanent deletes do too. The model never types passwords, and keys stay in the Android Keystore.
- **A full chat app.** Memory, web search with sources, voice input, routines, a Today brief, home-screen widgets and notifications that can act.
- **Plan limits handled honestly.** A ChatGPT plan sign-in reports no usage data, so the app links to "Manage usage" in ChatGPT settings. After a usage limit, automatic requests stop for an hour while what you type still goes through.
- **Benchmark suite** in `bench/`, with graded rubrics, blind judge packets and a score report.

Anyone with an earlier test build must uninstall it first: those were signed with a different key and carry a higher version code.

[0.0.3]: https://github.com/joungminsung/openphoneuse/releases/tag/v0.0.3
[0.0.2]: https://github.com/joungminsung/openphoneuse/releases/tag/v0.0.2
[0.0.1]: https://github.com/joungminsung/openphoneuse/releases/tag/v0.0.1
