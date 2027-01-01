# Design rules: photo app like the BCC app and the BCC websites

Basic idea: Material 3 Expressive, Google's open design system for everybody (https://m3.material.io).
Round, friendly, springy movements. Logos, pictures and texts are our own.

## 1. Theme (Android, Jetpack Compose)
- `MaterialExpressiveTheme(colorScheme, motionScheme = MotionScheme.expressive(), shapes)`
- Colors: from Android 12 on dynamicLight/DarkColorScheme (Material You). Older phones: Google blue as the fallback palette:
  - light: primary #0B57D0, primaryContainer #D3E3FD, onPrimaryContainer #041E49, secondaryContainer #C2E7FF,
    tertiary #146C2E, background/surface #F8FAFD, onSurface #1F1F1F, onSurfaceVariant #444746,
    surfaceContainer #F0F4F9, surfaceContainerHigh #E9EEF6, outlineVariant #C4C7C5, error #B3261E
  - dark: primary #A8C7FA, primaryContainer #0842A0, onPrimaryContainer #D3E3FD, background/surface #131314,
    onSurface #E3E3E3, surfaceContainer #1E1F20, surfaceContainerHigh #282A2C, outlineVariant #444746, error #F2B8B5
- Light/dark follows the system (isSystemInDarkTheme), no switch of our own.
- Shapes: extraSmall 8dp, small 12dp, medium 16dp, large 24dp, extraLarge 32dp (dialogs 32dp, cards 24dp).
- Only colors from MaterialTheme.colorScheme, never fixed hex values in the UI code.

## 2. Building blocks
- LargeTopAppBar at the top (large title, shrinks while scrolling).
- Lists in groups: group title (titleSmall, color primary, 20dp space above), rows in a rounded area (surfaceContainer).
- Settings row: icon on the left in a 40dp circle (primaryContainer/onPrimaryContainer), title (titleMedium) + subtitle
  (bodyMedium, onSurfaceVariant), switch with a tick icon in the thumb on the right. The whole row can be tapped.
- 2–3 choices: segmented buttons instead of a dropdown.
- Pill-shaped buttons. Main action = Button (filled), secondary action = FilledTonalButton, unimportant = TextButton.
  Only one filled main action per screen.
- Empty states: large icon in a primaryContainer circle, title (titleLarge), a short sentence, everything centered.
- Profile picture without a photo: circle in primary with the first letter of the name.
- Progress: LinearWavyProgressIndicator / CircularWavyProgressIndicator, LoadingIndicator while loading.
- Dialogs: AlertDialog with an icon at the top. Confirming a deletion with a red button (error).
- Photo grid like Google Photos: 2dp gaps, slightly rounded corners, grouped by month/day with a sticky date heading.

## 3. Movement
- Springs instead of a fixed duration: MaterialTheme.motionScheme (defaultSpatialSpec / fastSpatialSpec …). Slight overshoot.
- Changes of screens and states with AnimatedContent / AnimatedVisibility.
- List entries: short fade-in + sliding up slightly.
- Buttons change their shape slightly while pressed.
- IMPORTANT (crash in the BCC app): springs overshoot. Always limit animated corner radii, sizes and alpha
  (radius.coerceAtLeast(0f), alpha.coerceIn(0f, 1f)). A negative corner radius makes Compose crash.

## 4. Texts
- Short and for everybody (“Back up photos” instead of “Initialise backup synchronisation”).
- Subtitles say what happens when you switch something on.
- Server errors: show the field `detail` as it is. No network: say that the server cannot be reached and to try it at home
  in the Wi-Fi or with the VPN switched on in the BCC app.
- No technical terms (token, API, SHA-256) in the interface.

## 5. Desktop/web
- **MediaSorter since 1.0.5 (23 December 2026):** fixed colors “Schmetterling” (butterfly) instead of Google blue, values only in `ui/theme.slint`, the same as in
  Gallerie (`ui/Theme.kt`). Icon: the color ring in pink, violet and turquoise on dark violet (`icons/icon.svg`, make it again with `icons/render.sh`).
- Same look: font “Google Sans Flex” / “Google Sans Text”, otherwise Inter/system-ui.
- Radius 8/12/24/28px. Curves: standard cubic-bezier(.2,0,0,1), spring cubic-bezier(.34,1.45,.64,1).
- Pill buttons with ripple, dialogs/bottom sheets spring in.
- The same color tokens, light/dark through the system.

## 6. Check before every version
- Light AND dark, small phone and font size 130 % – nothing cut off.
- Everything that can be tapped is at least 48dp.
