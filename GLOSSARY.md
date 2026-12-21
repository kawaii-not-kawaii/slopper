# Glossary

Domain and architecture terms used in Slopper. Keep entries short; link to the code that embodies them.

## Window policy

The single owner of window-wide state: screen orientation, keep-screen-on, and system-bar
visibility. Screens never read or restore this state themselves; they declare a
**window request** and the policy resolves it. Created once per Activity in `MainActivity`.
Code: `core/ui/.../window/WindowPolicy.kt`.

## Window request

What one screen asks of the window while it is composed (e.g. the player asks for
landscape, screen-on, immersive). The newest live request wins; when none remain the window
returns to its default. Declared with `WindowRequestEffect`.
