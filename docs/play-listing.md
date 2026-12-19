# Google Play store listing — ArtFlow

Draft listing for the implemented offline editor. Publish only after the release gates in
[release sign-off](release/RELEASE_SIGNOFF.md) are satisfied. The development goals in `agent.md`
remain goals, not a claim that every phase has been delivered.

## App details

| Field | Draft value |
|---|---|
| App name | ArtFlow: Digital Art Studio |
| Category | ART_AND_DESIGN |
| Suggested tags | Drawing, Painting, Illustration, Animation |
| Application ID | com.artflow.studio |

Before creating the Play application, confirm ownership and availability of the application ID,
app name, icon and store artwork. This repository cannot establish those account-level facts.

## Short description

Paint, layer and animate offline. Export PSD, video and time-lapse replays.

## Full description

ArtFlow is an offline digital painting studio for Android. Create a canvas, paint with a stylus
or your finger, build up layers, and export a separate copy to share or keep.

PAINT AND EDIT
Control brush size and opacity with pressure on supported styluses. Use StreamLine to steady
your strokes. Hold at the end of a stroke to snap a line, ellipse or circle with QuickShape.
Drag the colour swatch onto the canvas to fill an area with ColorDrop. Add gradients, draw
shapes and rasterise text. Choose colours with the picker, harmonies and saved palettes.
Smudge, clone, heal or reshape details with Liquify.

WORK WITH LAYERS
Reorder, duplicate, group and merge layers, insert photos as new layers, import the layers of a
PSD file, and cut, copy and paste selections onto new layers. Adjust opacity and blend modes,
protect alpha, and use clipping masks, layer masks, adjustments and filters. The layer count
and undo history depend on canvas size and available memory.

DRAW WITH GUIDES
Use symmetry, perspective, isometric and 2D grid guides with snapping. Select areas with
geometric, lasso and magic-wand tools, then combine, feather or save your selections. Move,
scale, rotate or flip the selected pixels. Use Distort to move individual corners or Warp to
reshape the artwork with a mesh.

ANIMATE
Arrange frames in a timeline, use onion skinning and preview playback. Export a GIF, animated
PNG, MP4 video or a ZIP of PNG frames. MP4 needs a compatible device encoder and uses an
opaque background.

SAVE AND EXPORT
With time-lapse recording enabled, captured drawing frames can be exported as an MP4 replay.
Projects are stored privately with autosave and recovery. When an autosave is found, save it
as a separate artwork to keep both versions. Export PNG, JPEG, WebP, TIFF, PDF or layered PSD.
Save an export using the Android file picker, share it with another app, or publish a supported
image or video to the gallery.

PNG and PSD support transparency. JPEG uses an opaque background. PDF keeps the artwork's
aspect ratio on the chosen page. PSD export preserves supported raster layers, groups and
masks. Some effects, resized masks and feathered selections require a visible composite with
hidden source layers. Review export warnings before editing the file in another app.

PSD import brings in supported raster layers, names, offsets, opacity, blend modes and
visibility. Sixteen-bit channels are reduced to 8-bit. ArtFlow cannot edit Photoshop
adjustments or smart objects, or import 32-bit channels. CMYK conversion is approximate.
PSD import ignores embedded ICC profiles and auxiliary alpha or spot channels. Some files
open as one flattened image.

Undo and redo are available through buttons and two- and three-finger taps. Settings include
themes, brush preferences and an offline privacy policy.

No account, advertising, analytics or developer network connection is required. Android backup
and device transfer follow your device settings and may use your cloud account. Exported or
shared copies are handled by the app or document provider you choose. Keep separate copies of
important artwork. Large projects may exceed Android backup limits.

## Console declarations — publisher review required

Complete the Data safety form even when the app reports no developer collection. Review the
final merged manifest, packaged SDKs, backup behaviour and user-initiated exports before answering.
An absent INTERNET permission is evidence about this app's networking, not an exemption from the
form. Internal-test-only apps have different form requirements from closed/open/production tracks.

Provide an accessible public privacy-policy URL in Play Console and verify its text matches
[privacy-policy.md](privacy-policy.md) and the in-app Settings policy. A repository file is not
proof that a Play Console field has been completed. Supply the publisher's actual contact and
identity information; do not invent it from a GitHub account name.

Complete the content-rating and target-audience questionnaires accurately. The repository does
not assign an IARC rating, establish eligibility for child-directed distribution, or guarantee
approval. There is no in-app social feed; exports can be shared to other installed apps.

## Store assets

Capture screenshots from the release candidate on actual supported devices: gallery, painting,
layers and masks, colours, guides, animation and export. Do not use invented screenshots or show
unimplemented features. Prepare the store icon, feature graphic and device-specific screenshot
sets against the current Console asset rules. Include accessible text and show real artwork that
you own or have permission to distribute.

## Release notes draft

Save a recovered autosave as a separate artwork. Saved selections now follow canvas crops,
rotations and resizing. Animated PNG and PNG sequence exports retain Display P3 colour and
print resolution. Brush controls are easier to use with a keyboard or large text.

## Publisher references (checked September 17, 2026)

- Target API: https://support.google.com/googleplay/android-developer/answer/11926878
- Data safety: https://support.google.com/googleplay/android-developer/answer/10787469
- Privacy policy: https://support.google.com/googleplay/android-developer/answer/10144311
- Android backup: https://developer.android.com/identity/data/autobackup

Recheck these policies at submission; this document does not guarantee Play approval.

## Store graphics

Generated from the launcher icon's vector paths (`app/src/main/res/drawable/ic_launcher_foreground.xml`):

| Asset | File | Play requirement |
|---|---|---|
| Hi-res icon | [`docs/store/icon-512.png`](store/icon-512.png) | 512 × 512, 32-bit PNG |
| Feature graphic | [`docs/store/feature-graphic-1024x500.png`](store/feature-graphic-1024x500.png) | 1024 × 500, no alpha |

Phone and tablet screenshots must be captured from the signed release build on real devices.
