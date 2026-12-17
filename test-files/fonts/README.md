# Fonts for the demo file

`fireworks-demo.png` (made by `test-scripts/demo.jsf`) uses these to show every state of the app's Fonts panel:

| State | Font | How |
|---|---|---|
| installed | Georgia, Verdana, Arial, Times New Roman | ship with macOS and Windows |
| added | DejaVu Serif | not installed on the converting computer: drop `DejaVuSerif.ttf` on the Fonts panel |
| added, not used | Open Sans | drop `OpenSans-Regular.ttf` too; the demo file doesn't use it |
| missing | Sylfaen | a Windows font, not on macOS and not shipped here |

Licences: DejaVu Serif 2.37 (the official release) is under the Bitstream Vera licence with DejaVu's changes in the
public domain (`LICENSE-DejaVu.txt`); it installs on Windows XP, which the Fireworks test machine runs. Open Sans
Regular (Google, a 2011 webfont build) is under the Apache License 2.0 (`LICENSE-Apache-2.0.txt`).
