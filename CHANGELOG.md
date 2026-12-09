<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# Turtle Commander Changelog

## [Unreleased]

## [0.7.136] - 2026-12-09

### Added

- Synchronize Directories (Ctrl+Shift+S) compares the folders of both panels and copies the differences

### Fixed

- Importing a theme named Default no longer replaces the built-in theme
- Up and Down in the command line step from the cursor when files are marked
- Copy as > Parent Path on a tab inside an archive copies the folder above it in the archive
- Properties of an archive entry show its archive path, and a date at the epoch is shown
- A folder link can be copied or moved into the folder it points to
- A relative link created in a folder that is itself a link points to the right file
- Renaming a file to the name of its own hard link asks what to do instead of doing nothing
- A second Backspace while leaving an archive no longer lands in the temp folder
- A folder entered during a long change inside an archive stays shown when the change ends
- A delete inside an archive is saved when the tab leaves the archive while files are counted
- A search result inside a nested archive opens in that archive
- Exported color rules keep leading and trailing spaces of a pattern
- Links pointing outside an archive are removed after an extraction by the system 7-Zip

## [0.7.135] - 2026-12-08

### Added

- Quick view (Ctrl+Q) previews the entry under the cursor in the other panel

### Fixed

- A move out of an archive shown in a background tab is saved to that archive
- Editing a link inside an archive changes the file it points to instead of replacing the link
- A 7z archive with repeated or case-colliding names keeps the first one and opens read-only
- Files moved out of a tar that cannot be read are no longer delivered as zeros
- Tar and PAK entries are no longer read from an archive that another program changed
- A tar member stored more than once shows its newest content
- Two files of the same name in one copy or move no longer replace each other
- Overwriting keeps the old file or archive entry when the new one cannot be read

## [0.7.134] - 2026-12-07

### Fixed

- Cut, paste and nested-archive changes work after a zip was saved
- Copying between two zip archives is no longer refused as "into itself"
- Copy as CSV/JSON and search results inside an archive use the shown path
- Color rules apply their font style and size
- Partly styled command-bar buttons keep the rest of their own font
- Multi-rename handles very long file names
- Split by number of parts writes exactly that many parts
- Two tabs inside a deeply nested archive pick up each other's changes
- Refresh keeps unchanged thumbnails
- Content search can be canceled or paused inside a large file
- Extract creates the symbolic links of an rpm package instead of dropping them
- Extracting a folder link into a zip archive is reported
- Extract keeps tar and cpio hard links and folder times
- Search treats a link to a folder as a folder
- Combine refuses a set with a missing part
- A folder link copied before its folder stays a folder link on Windows

## [0.7.133] - 2026-12-05

### Fixed

- Symbolic links can be copied on Windows with Developer Mode
- Extract creates the tar and cpio symbolic links that point outside the archive, or reports them
- The thumbnail of an image replaced by an unreadable file is dropped
- A color rule with an enormous relative date amount no longer matches the wrong files
- A slow folder listing, tree rebuild or archive open no longer replaces what the tab shows by then
- Cancel works while files are still being counted
- Files moved into an archive stay at their source until the archive is saved, so a failed save loses nothing
- A nested archive can be saved again after a failed save, and one deleted from its parent archive is not put back
- Packing no longer includes the archive's own temporary files
- Splitting a file no longer touches unrelated ".part" or ".tc-old" files, and a late cancel keeps the older parts
- Undoing a multi-rename no longer deletes a file that replaced a folder the rename created
- A pipe or device entry in a tar or cpio archive that is overwritten with an empty file is saved as a regular file

## [0.7.132] - 2026-12-04

### Fixed

- Tab menu Copy as > Name inside an archive copies the archive or folder name
- The settings page no longer stays "modified" when a saved font size is outside 8 to 48
- Extract no longer reads the archive a second time to count its entries
- Typing in the quick filter and changing folders fill only the view that is shown
- Opening a zip reads its entry list one time less
- A file whose name starts with ".tc-materializing-" is no longer dropped when an archive is saved
- Packing over an existing archive keeps the old archive when some files could not be packed
- "Rename Existing" inside a zip archive renames both files
- A failed multi-rename puts swapped names back, and a failed undo leaves the files under their new names instead of temporary ones
- A split that fails while replacing an older set of parts leaves the old parts and their checksum file intact
- Replacing a file in an archive with one of the same size and date is saved
- Files moved into an archive are put back when the archive cannot be saved
- Two tabs inside the same nested archive no longer overwrite each other: the other tab picks up a saved change, and an out-of-date copy is not saved over it

## [0.7.131] - 2026-12-03

### Removed

- Settings saved by old versions in formats no longer used are not converted anymore

### Fixed

- In the tree view, with files marked, copy, move and delete no longer also take the unmarked file under the cursor
- Refreshing a folder keeps the marked files and the quick filter
- A tab showing all nested files notices changes deep in the tree when you return to it, and no longer rereads an unchanged tree
- Refresh updates the colors given by "contains" rules
- A changed image gets a new thumbnail without a manual refresh
- Dragging files out of a tar, 7z or similar archive no longer freezes the IDE while they are read
- Folder sizes, Properties, search, pack and moves between file systems no longer run in circles through junctions that point at each other

## [0.7.130] - 2026-12-02

### Fixed

- A tar archive with sparse files shows their real size and is no longer rewritten after one of them is read
- Saving a changed tar, cpio, zip or 7z archive no longer resets the dates of its folders and symbolic links
- Hard links in tar and cpio archives stay hard links when the archive is saved, instead of becoming full copies
- A PAK archive with repeated names or entries pointing outside the file opens read-only instead of losing them on save
- Static libraries made by BSD or macOS ar open writable with their real member names, and their symbol table is kept up to date instead of going stale
- Moving a symbolic link onto a file of the same name in a zip no longer deletes that file before failing
- Extracting an archive recreates its symbolic links instead of copies or empty folders
- Packing to zip stores the files behind a symbolic link to a folder instead of an empty folder

## [0.7.129] - 2026-12-01

### Fixed

- Cancelling the opening of an archive no longer leaves a half-read archive that another tab could open and save
- On Windows, a file in an archive whose name ends in a dot or space no longer opens or copies out as zeros
- Extracting into an archive is refused while another program has it open, and is saved even if the tab leaves the archive first

## [0.7.128] - 2026-11-30

### Added

- Change Timestamps in the file context menu edits the modified, created and accessed times of files and directories
- Rename to a relative path such as `sub/new.txt` moves the file there and offers to create the missing directories
- Multi-rename accepts relative paths in the new name, lists the directories it will create, and removes them on undo

### Fixed

- Multi-rename inside an archive keeps file contents and can rename directories in a zip
- Rename inside an archive refuses names with path separators or ".." instead of moving the entry elsewhere
- Content search reads files of unknown type and files that are not UTF-8
- Search started inside a zip searches the archive, not the disk

## [0.7.127] - 2026-11-29

### Fixed

- Copying a hash of, viewing, or showing a thumbnail for a named pipe no longer hangs
- Split and Combine replace read-only files left by an earlier run instead of failing
- A selection made in the tree view while it is still loading is kept
- Saving a theme under an existing name asks before replacing it
- Properties falls back to the built-in dialog on Linux when the file manager does not answer

## [0.7.126] - 2026-11-27

### Fixed

- Switching to a tab no longer freezes the UI while a slow folder is checked for changes
- Deleting, renaming or creating a file or folder inside an archive is saved even if the tab leaves the archive before the operation finishes
- Changing an archive that another program has open is refused up front instead of failing when the archive is saved
- Going to another folder while an archive is still opening no longer pulls the tab into the archive afterward
- Packing files from inside an archive keeps working, and saves its deletions, if the tab leaves the archive before packing ends
- Another program can no longer lock an archive while files inside it are being changed
- Saving a PAK archive that would grow past 4 GB fails with a message instead of writing a broken archive
- An archive with entry names Windows cannot keep (trailing dot or space, device names) or that point outside the archive opens read-only instead of renaming or dropping them on save
- Static libraries keep a 64-bit symbol table when a member is renamed or deleted, and libraries with a Microsoft linker index open read-only instead of losing it

## [0.7.125] - 2026-11-24

### Fixed

- A multi-rename that fails partway puts every file back under its old name and refreshes the list
- cd d: in the command line goes to the root of drive D instead of leaving the tab on a broken path
- A file created while a folder is being listed is no longer missing from the list until the next refresh
- Multi-rename keeps a mistyped placeholder such as [Name] or [Count] visible instead of expanding it to nothing
- Combine reads .crc files from other tools whose file names are not UTF-8

## [0.7.124] - 2026-11-23

### Fixed

- Close Others, Close All and Close Tabs to the Left/Right leave keyboard focus in the remaining tab
- A new tab no longer starts in show-all-nested-files mode because the current tab is in it
- Selection actions in a search tab's menu are disabled instead of acting on another tab
- Copy, Pack and content search no longer hang on a named pipe on Linux and macOS; the pipe is skipped or reported

## [0.7.123] - 2026-11-22

### Fixed

- "Cannot add an action twice" error when the plugin starts with several projects open
- Search date bounds need a four-digit year and no longer depend on the system locale
- Combine creates the result with normal file permissions on Linux and macOS, not owner-only
- A file replaced by one with an older modification time gets a fresh thumbnail
- Properties on GNOME-based desktops works for paths that contain an apostrophe
- A command-line command that waits for keyboard input no longer hangs; it gets an empty input

## [0.7.122] - 2026-11-21

### Fixed

- Split and Combine dialogs reject invalid target paths, file names with separators and chunk sizes that would create too many parts
- Deleting the selected theme restores the Default styles in the settings editors
- Up and Down in the color rules list move a rule by one row even when priorities are equal
- Pack dialog switches the format when you type a .zip or .tar.gz extension
- Multi-rename no longer reports a conflict for files in different folders that get the same name
- A Contains color rule no longer makes the panel repaint endlessly on a folder that cannot be read
- Read-only files on Windows can be deleted and overwritten
- Search, the nested-files listing and Pack no longer loop through a junction that points to a parent folder

## [0.7.121] - 2026-11-20

### Fixed

- Leaving an archive while it is being saved no longer drags the tab back into it
- Closing a tab or leaving the outer archive while an archive is still opening no longer leaves it open and locked
- With two zip archives open, Open in New Tab opens the directory in the right archive
- Compare Files works for files inside archives
- Add to Favorites is no longer offered for folders inside archives, where it stored an unusable path
- In the single-panel layout a search result opens in the visible panel, and Tab in the command line shows the panel it switches to

## [0.7.120] - 2026-11-19

### Fixed

- Bottom bar buttons and the command line act on the panel you were last in when focus is in the quick filter, path field or command line
- Insert and Space in tree view keep the cursor in place or move it to the next row instead of losing it
- When the quick filter hides every marked file, operations act on the file under the cursor instead of doing nothing
- Switching the view while showing all nested files keeps only the selected file selected, not every file with the same name
- List, thumbnail and tree views keep the cursor on refresh

## [0.7.119] - 2026-11-18

### Fixed

- Editing an ar or .deb archive keeps the member order, and a .a symbol table survives renames and deletions
- Non-ASCII file names in cpio archives and rpm packages are no longer garbled
- Renaming a folder inside a tar, cpio, 7z or zip archive keeps the permissions and owners of its contents
- Saving a PAK archive fails with a message instead of silently dropping a file whose name is too long or not ASCII
- Device nodes and FIFOs in tar and cpio archives are kept when the archive is rewritten
- An archive holding a file name that is not valid on this system opens read-only instead of being rewritten with the changed name
- Symlink entries in a zip archive stay symlinks after the archive is edited
- Legacy zip file names are decoded with the DOS code page they were written in, and keep their original bytes when the archive is rewritten
- Viewing a file inside an archive during a refresh can no longer cause the unmodified archive to be rewritten

## [0.7.118] - 2026-11-17

### Fixed

- An archive opened inside a read-only archive is read-only, instead of silently dropping edits
- Tar and cpio symlinks pointing outside the archive are kept when the archive is rewritten
- A tar file reached through a symlink inside the archive no longer reads as zeros
- A read error in the middle of a file no longer corrupts the rest of a tar.gz being packed
- Renaming a symlink to the name of its own target no longer replaces the target
- Packing same-named items from different folders keeps them apart instead of overwriting one with another

## [0.7.117] - 2026-11-16

### Fixed

- Pack refuses an archive path inside an item being packed, which "Delete files after packing" then deleted
- Files copied or moved into an archive are saved even if its tab leaves the archive or is switched away before the transfer ends
- A failed archive save is reported instead of being silent, and an archive that cannot be rewritten opens read-only

## [0.7.116] - 2026-11-15

### Fixed

- Drive Space dialog lists each volume once
- Move and delete progress no longer counts files behind a junction
- Packing a selection of only empty directories creates the archive
- Sorting a large directory reads settings and cell values once per sort instead of per comparison
- A directory size is no longer calculated twice when requested again before the first pass finishes
- Saving changes to an archive scans its temp directory once instead of twice

## [0.7.115] - 2026-11-14

### Added

- Diagnostics reporting to JetBrains Marketplace for plugin errors.

### Fixed

- Enter on an archive no longer checks the file on the UI thread
- Color rule preview resets when a font size or style override is cleared
- Pack dialog swaps the archive extension regardless of its case
- ar archives with duplicate member names open read-only instead of failing
- Edited ar members get their new modification time
- A path being typed in the breadcrumb field survives a background refresh of the same directory

## [0.7.114] - 2026-11-13

### Fixed

- Tab title at an archive root shows the archive name instead of "/" or the temp directory name
- Search results table shows only the columns enabled in Settings, in the configured order
- "Edit Search" updates the search tab title to the new pattern

## [0.7.113] - 2026-11-12

### Fixed

- Leaving the tree view in "show all nested files" mode no longer navigates into the selected file's directory
- Packing a zip inside a folder whose name ends with "!" no longer fails or writes to the wrong path
- "Case sensitive" glob search is honored on Windows, and archive entries with characters like ":" in their names no longer abort the search
- A search that fails unexpectedly reports the error instead of staying at "Searching…"
- Color rules with a "Contains" matcher list directories in the background instead of while painting rows
- Theme Save, Rename, Delete, Import and Reset in Settings are only persisted on OK/Apply and undone by Cancel; "Default" cannot be overwritten
- "Extract to Subdir" inside a tar, 7z or other extracted archive defaults to the folder beside the archive instead of the temp directory
- Edits to files inside archives are written back even when the temp path is reported under another spelling (8.3 names, symlinks)
- Create Link, Copy and Move from the unfocused panel's context menu target the real other panel
- Editing a file inside a 7z no longer strips attributes, Unix modes and creation times from the other entries
- Refresh, mkdir or rename in an archive tab waits for a running copy into that archive instead of closing it underneath

## [0.7.112] - 2026-11-10

### Fixed

- Search dialog rejects NaN, Infinity and overflowing size bounds instead of searching for "more than 0 B"
- Renaming a directory inside a tar, pak or fallback zip no longer zero-fills its unopened files on repack
- Renaming a file to the same name with different case works on Windows and macOS, locally and inside archives
- A dangling symlink inside a tar, cpio or rpm no longer fails the open or leaks the temp directory
- Multi-volume RAR archives list files from every volume and read them in any order
- Copying a tree with a junction that points back into it reports the junction instead of recursing forever
- Delete inside an archive is always permanent instead of failing to reach the Recycle Bin
- Pressing Enter twice on a large archive while it opens no longer attaches it twice
- New tab from inside an archive opens in the same archive directory instead of on the raw temp path

## [0.7.111] - 2026-11-09

### Fixed

- Size color matcher rejects an inverted Between range and overflowing values
- Color rule matchers are sorted once per rule instead of on every match
- Settings page measures the thumbnail cache size off the UI thread
- Deleting project files through the IDE refreshes each directory once instead of once per file
- Copy and move no longer walk the whole destination tree to invalidate the listing cache
- Closing an archive drops its files from the copy/cut buffer
- Open in Turtle Commander keeps focus on the selected file instead of the first widget in the tool window

## [0.7.110] - 2026-11-07

### Fixed

- Color rules with equal priority now win in the order the settings table shows
- Cancelling a content search stops inside a large file
- Open in Explorer inside an archive reveals the archive file instead of a temp folder

## [0.7.109] - 2026-11-05

### Fixed

- Invalid date/time patterns are rejected in settings instead of saved
- A favorite with an invalid path no longer breaks the tool window
- Search results no longer steal focus when they arrive
- Applying settings keeps focus and the panel splitter unless the layout changed
- Right-clicking empty space in list, thumbnail and tree views no longer targets a nearby file, and the tree targets the clicked file
- Favorites added in settings use the same path format as those added from a panel

## [0.7.108] - 2026-11-04

### Fixed

- Thumbnails show the new size after changing it while they load
- A damaged thumbnail cache file is rebuilt instead of hiding the thumbnail
- The thumbnail disk cache is capped at 256 MiB

## [0.7.107] - 2026-11-03

### Fixed

- Folders reached through a junction or symlink on Windows keep their path instead of jumping to the target
- Empty folders in ISO images are shown
- Tar archives with many hard links open in one extra pass instead of one per link
- Saving changes into zip, tar and ar archives uses buffered writes

## [0.7.106] - 2026-11-02

### Fixed

- ISO images can be renamed or deleted while open, and images under 514 KiB open
- RAR archives can be renamed or deleted while open
- Reopening an archive right after closing its last tab waits for the close to finish
- Packing files from inside a ZIP archive no longer fails
- Actions invoked while neither panel has focus target the last active panel instead of the right one
- The gear menu's Keymap entry selects the plugin's actions every time, not only the first
- Multi-rename keeps a trailing dot in file names
- Huge counter widths or random lengths in multi-rename no longer run out of memory
- Multi-rename detects case-only collisions per directory (also on macOS) and case-insensitive search matches non-ASCII letters
- The command line understands `cd..`, `cd\` and `cd /d`
- Select/Unselect Group works inside archives holding names that are invalid on Windows

## [0.7.105] - 2026-11-01

### Fixed

- Column widths are kept when switching to another view and back
- A slow folder expansion finishing after a tree refresh no longer collapses the tree
- Double-clicking empty space in a panel no longer opens the entry under the cursor
- Panel cell renderers reuse colors, fonts and icons instead of allocating them on every paint

## [0.7.104] - 2026-10-30

### Fixed

- Navigating or closing the quick filter no longer populates the panel twice
- Opening a new tab no longer lists its directory twice
- Search results are appended incrementally instead of reloading the whole table, and the selection no longer jumps while results arrive
- Color rules in "winner" mode stop evaluating once the highest-priority match is found

## [0.7.103] - 2026-10-29

### Added

- Dialog asks user what to do on collisions during renaming a single file

### Fixed

- Improved font handling in the Settings dialog

## [0.7.102] - 2026-10-28

### Fixed

- "Open in Associated Application" inside ISO, PAK, RAR and tar archives no longer hands the app an empty file
- A directory listing still in flight when the directory was modified could re-populate the listing cache with the stale snapshot

## [0.7.101] - 2026-10-27

### Added

- `Ctrl-ENTER` as a default shortcut for the "Run" action

### Fixed

- File size and date in the panel update immediately after saving the file in the IDE editor

## [0.7.100] - 2026-10-26

### Added

- "Run" action in the file context menu for executable files

## [0.7.99] - 2026-10-25

### Added

- Add "Open in Turtle Commander" action to the different menus across the IDE

## [0.7.98] - 2026-10-23

### Added

- Option (on by default) to keep the favorite icon on a tab navigated into subdirectories of the favorite

### Fixed

- Editing, copying, deleting or renaming inside an extracted archive no longer re-extracts the whole archive after repacking it
- Speed search in the table view matches only file names (with extension), no longer sizes, dates or owners
- A slow directory listing no longer overwrites a navigation requested after it

## [0.7.97] - 2026-10-22

### Added

- Tabs from favorites receive a custom icon if the favorite has one

### Fixed

- Return focus to the last active panel after opening settings or About dialog

## [0.7.96] - 2026-10-21

### Fixed

- Optimized nested archives handling
- Fixed editing breadcrumbs

## [0.7.95] - 2026-10-20

### Added

- Support thumbnails inside archives

### Fixed

- Optimized content search inside `.tar.gz` archives

## [0.7.94] - 2026-10-18

### Fixed

- Fixed potential OOM on very large `.cab` files
- Fixed corner cases in split/combine operations

## [0.7.93] - 2026-10-17

### Fixed

- Fixed deleting temporary files after opening read-only archives
- Fixed tar archiver ignoring original file permissions
- Fixed search in the root directory that is a symlink 

## [0.7.92] - 2026-10-16

### Changed

- Errors during editing files inside archives are now reported to the user instead of being silently ignored

### Fixed

- Attempts to pack into a read-only archive are handled correctly
- Preserve mtime during archive operations

## [0.7.91] - 2026-10-15

### Added

- Support ANSI-encoded filenames for zip archives

### Fixed

- Multi-stream gz/bz2/xz were truncated after the first member
- Fixed reading hard links for cpio and RPM
- Renaming directories inside zip files now works correctly

## [0.7.90] - 2026-10-14

### Changed

- If extraction of any file fails, archive is opened in read-only mode
- Delayed overwriting of the original archive until the repacking is complete

### Fixed

- Repacking errors propagate to the user instead of being silently ignored

## [0.7.89] - 2026-10-13

### Fixed

- After packing into the other panel's directory, that panel is refreshed and the new archive selected even when focus has moved elsewhere
- Fixed potential symlink escape

## [0.7.88] - 2026-10-12

### Fixed

- Shift+F1 (Pack) and Shift+F2 (Extract) now work from the keyboard, not only from the context menu
- Alt+F7 search results open in the panel the search was started from
- "Open in New Tab" from the context menu opens the tab in the right-clicked panel
- Home and End work in list, thumbnail and tree views

## [0.7.87] - 2026-10-11

### Fixed

- Improved custom command execution

## [0.7.86] - 2026-10-09

### Changed

- Optimized moving files across the same volume

## [0.7.85] - 2026-10-08

### Fixed

- Opening large `iso`, `rar`, `pak`, `tar` and some `zip` archives on Windows no longer writes gigabytes of zeros to the temp directory

## [0.7.84] - 2026-10-07

### Fixed

- A symlink in a `tar`, `cpio` or `rpm` archive no longer overwrites its target's timestamp

## [0.7.83] - 2026-10-06

### Fixed

- Renaming inside a nested archive is now written back to the parent archive instead of being lost on exit

## [0.7.82] - 2026-10-05

### Fixed

- Tab headers no more overlap view mode buttons
- Deleting or moving a Windows junction no longer wipes or drains the directory it points to

## [0.7.81] - 2026-09-29

### Fixed

- Fixed selecting files on an empty panel

## [0.7.80] - 2026-09-28

### Fixed

- Improve Split/Combine operations with relative paths

## [0.7.79] - 2026-09-26

### Fixed

- Optimized read operations for all flavors of `.tar` archives

## [0.7.78] - 2026-09-25

### Fixed

- Fixed copying/moving files through cyclic symlinks

## [0.7.77] - 2026-09-24

### Fixed

- Copy/move onto a dangling symlink no longer fails with no overwrite prompt

## [0.7.76] - 2026-09-23

### Fixed

- Favorites editor in Settings now edits the favorites of the project the dialog was opened from, not the first open project

## [0.7.75] - 2026-09-19

### Fixed

- Improved applying default values in settings UI

## [0.7.74] - 2026-09-18

### Added

- JDK runtime images can be browsed

### Changed

- "Open In → Turtle Commander" on a class or resource inside a library jar now opens the jar in the archive browser

## [0.7.73] - 2026-09-17

### Fixed

- Multi-Rename tool now correctly handles patterns with special characters on Windows

## [0.7.72] - 2026-09-16

### Fixed

- Fixed potential slow tab closing

## [0.7.71] - 2026-09-15

### Fixed

- Optimized status bar rendering

## [0.7.70] - 2026-09-14

### Fixed

- Temp directory cleanup no longer sweeps away old but still used temp directories

## [0.7.69] - 2026-09-13

### Fixed

- Repacks try to preserve original archive's file mode

## [0.7.68] - 2026-09-12

### Fixed

- File operations inside read-only archive are now correctly blocked

## [0.7.67] - 2026-09-11

### Changed

- Image cache is now capped in memory, also added a negative cache for failed thumbnails

## [0.7.66] - 2026-09-10

### Fixed

- Make `zip` and `tar` preserve file modes during repack

## [0.7.65] - 2026-09-09

### Fixed

- Improved saving tab state

## [0.7.64] - 2026-09-08

### Fixed

- Fixed opening GNU `.a` archives with `/` member

## [0.7.63] - 2026-09-07

### Fixed

- Improve archive performance with buffering

## [0.7.62] - 2026-09-06

### Fixed

- Combining files now correctly handles the case when exception occurs during the process

## [0.7.61] - 2026-09-05

### Fixed

- Splitting a file into multiple parts now doesn't overwrite existing chunks when canceled

## [0.7.60] - 2026-09-04

### Fixed

- Improved handling of filenames inside archives invalid on Windows

## [0.7.59] - 2026-09-03

### Changed

- Extract contents of RAR archives lazily when possible

## [0.7.58] - 2026-09-02

### Fixed

- Fixed Select Files / Unselect Files throwing an uncaught exception on an invalid mask

## [0.7.57] - 2026-09-01

### Fixed

- Fixed sizes just below a unit boundary displaying as e.g. "1024.0 KiB" instead of "1.0 MiB"

## [0.7.56] - 2026-08-31

### Changed

- Tabs opening the same archive now share a single live view

### Fixed

- Fixed duplicating a tab that is browsing an archive

## [0.7.55] - 2026-08-30

### Fixed

- Fixed cursor positioning when applying a quick filter on a sorted table

## [0.7.54] - 2026-08-29

### Fixed

- Improved calculation of file size units

## [0.7.53] - 2026-08-28

### Fixed

- Improved drive polling

## [0.7.52] - 2026-08-27

### Added

- "Open in Terminal" + Shift now opens a separate terminal window with Administrator privileges on Windows

## [0.7.51] - 2026-08-26

### Fixed

- "Append to existing archive" now doesn't fail when the archive gets deleted or moved while the dialog is open

## [0.7.50] - 2026-08-25

### Fixed

- Improved Multi-Rename logic for short filenames

## [0.7.49] - 2026-08-24

### Fixed

- Improved path resolving on Windows

## [0.7.48] - 2026-08-23

### Fixed

- Improved temp directory cleanup

## [0.7.47] - 2026-08-22

### Fixed

- Files with long Unicode names were sometimes missing from `.tar.gz` archives created by the plugin

## [0.7.46] - 2026-08-21

### Fixed

- Improved error handling in Multi-Rename tool

## [0.7.45] - 2026-08-20

### Fixed

- Don't remove temporary files and dirs of archives opened a long time ago but still in use

## [0.7.44] - 2026-08-19

### Fixed

- Fix packing unreadable files into a `.tar.gz` archive

## [0.7.43] - 2026-08-18

### Fixed

- "Delete files after packing" no longer deletes sources that failed to pack

## [0.7.42] - 2026-08-17

### Added

- Support standalone cpio archives

## [0.7.41] - 2026-08-16

### Added

- Support ARJ archives (`.arj`, `.cba`) as browsable archives

## [0.7.40] - 2026-08-15

### Changed

- Errors about a missing or outdated system 7-Zip now include the download URL and a "Download 7-Zip" link
- Opening a `.vhdx` with a 7-Zip older than 21.02 now reports the required and installed versions up front

## [0.7.39] - 2026-08-14

### Added

- Support virtual disk images (`.vhd`, `.vhdx`, `.vmdk`) as browsable archives (read-only, requires a system 7-Zip / p7zip tool; `.vhdx` needs 7-Zip 21.02+)

## [0.7.38] - 2026-08-13

### Added

- Support SquashFS images and snap packages (`.squashfs`, `.sqsh`, `.sfs`, `.snap`) as browsable archives

## [0.7.37] - 2026-08-12

### Added

- Support Zstandard compression (`.tar.zst`, `.tzst`, `.zst`)

## [0.7.36] - 2026-08-11

### Added

- Support Android split app bundles (`.xapk`, `.apks`, `.apkm`) as browsable ZIP archives

## [0.7.35] - 2026-08-10

### Added

- Support Windows Installer packages (`.msi`) as browsable archives (read-only, requires a system 7-Zip / p7zip tool)

### Fixed

- Entering a directory or archive no longer leaves the cursor scrolled out of view in table mode

## [0.7.34] - 2026-08-09

### Added

- Support Java module files (`.jmod`) as browsable archives (read-only)

## [0.7.33] - 2026-08-08

### Added

- Support Microsoft Cabinet archives (`.cab`) as browsable archives

## [0.7.32] - 2026-08-07

### Added

- Support 7z and tar comic book archives (`.cb7`, `.cbt`)

## [0.7.31] - 2026-08-06

### Added

- Support Doom 3 / id Tech 4 game data (`.pk4`) as browsable ZIP archives

## [0.7.30] - 2026-08-05

### Added

- Support LibreOffice / OpenOffice extensions (`.oxt`) as browsable ZIP archives

## [0.7.29] - 2026-08-04

### Added

- Support Universal Scene Description archives (`.usdz`) as browsable ZIP archives

## [0.7.28] - 2026-08-03

### Added

- Support Google Earth KML archives (`.kmz`) as browsable ZIP archives

## [0.7.27] - 2026-07-24

### Added

- Support XPS / OpenXPS documents (`.xps`, `.oxps`) as browsable ZIP archives

## [0.7.26] - 2026-07-23

### Added

- Support Windows app packages (`.appx`, `.appxbundle`, `.msix`, `.msixbundle`) as browsable ZIP archives

## [0.7.25] - 2026-07-22

### Added

- Support iOS app packages (`.ipa`) as browsable ZIP archives

## [0.7.24] - 2026-07-21

### Added

- Support VS Code / Visual Studio extensions (`.vsix`) as browsable ZIP archives

## [0.7.23] - 2026-07-20

### Added

- Support Android App Bundles (`.aab`) as browsable ZIP archives

## [0.7.22] - 2026-07-19

### Added

- More `Copy as` options: Date Created, Date Modified, User, Group, User:Group

## [0.7.21] - 2026-07-18

### Fixed

- Skipping files during a move no longer shows a spurious "Failed to move" error for their directory

## [0.7.20] - 2026-07-17

### Fixed

- Packing progress for `tar.gz` no longer counts failed files

## [0.7.19] - 2026-07-16

### Fixed

- Don't leave a temp directory behind when opening a nested archive fails

## [0.7.18] - 2026-07-15

### Fixed

- Cut files are no longer dropped from the paste buffer when the move fails or is canceled

## [0.7.17] - 2026-07-14

### Fixed

- Quick filter works in "Show all nested files" mode

## [0.7.16] - 2026-07-13

### Changed

- Added search dialog fields validation

## [0.7.15] - 2026-07-12

### Added

- Special handling of `cd` command

### Fixed

- Support UNC paths in breadcrumbs

## [0.7.14] - 2026-07-10

### Fixed

- MultiRename tool improved

## [0.7.13] - 2026-07-09

### Changed

- Improved font selectors

## [0.7.12] - 2026-07-08

### Changed

- Improved validation UX of colorization rules

## [0.7.11] - 2026-07-07

### Added

- Allow drag-and-drop extraction from archives

## [0.7.10] - 2026-07-06

### Fixed

- Reject symlink and hard-link entries that escape the archive root when opening tar/RPM archives
- Saving a file edited inside an archive now writes back every save, not just the first
- Editing two files from the same archive no longer loses the second file's changes
- Repacking an archive is now atomic: a failure mid-write no longer corrupts the original
- Leaving an archive no longer briefly freezes the UI
- Keyboard shortcuts (Close Tab, Copy/Cut/Paste) now act on the focused tab instead of the last right-clicked one
- Turtle Commander shortcuts no longer contend with the IDE's own when the panel is open but not focused
- The command bar only tracks Ctrl/Alt/Shift while the tool window has focus, not globally
- Closing the last search tab no longer leaves an empty, unusable panel

## [0.7.9] - 2026-07-03

### Added

- Associate `.tctheme` files with the plugin

### Fixed

- Don't delete source directory if cross-filesystem move fails
- Refuse to move directory into itself or its subdirectory

## [0.7.8] - 2026-07-02

### Added

- Colorization rules for named pipes

## [0.7.7] - 2026-07-01

### Added

- Recognize Unix named pipes (FIFOs) as a distinct file type

## [0.7.6] - 2026-06-30

### Added

- Option to open directories with one click

## [0.7.5] - 2026-06-29

### Changed

- Saving command history is now configurable

## [0.7.4] - 2026-06-26

### Changed

- Keep shell commands history

## [0.7.3] - 2026-06-25

### Added

- Command line (`Ctrl+E`) to run a shell command in the active panel's directory

## [0.7.2] - 2026-06-24

### Added

- Rename files/directories with one click

## [0.7.1] - 2026-06-23

### Added

- Custom icons for Favorites

## [0.7.0] - 2026-06-22

### Added

- Ability to replace file/directory icons depending on the matching rules

### Changed

- Improved colorization rules UI

### Fixed

- Command bar styling bug
- Breadcrumbs width is now calculated more accurately

## [0.6.11] - 2026-06-19

### Added

- Strikethrough effect for colorization rules (e.g., to mark broken symlinks)

## [0.6.10] - 2026-06-18

### Added

- "Show all nested files" directory view mode

## [0.6.9] - 2026-06-17

### Added

- Configurable export datetime format

## [0.6.8] - 2026-06-16

### Added

- Natural sort order (e.g., `file2.txt` comes before `file10.txt`) by default

## [0.6.7] - 2026-06-15

### Added

- Links column showing the hard-link count (Unix only, hidden by default — enable it in Settings)

### Changed

- Hide some columns on Windows completely, instead of showing empty values

### Fixed

- The UI no longer freezes on slow or disconnected network paths

## [0.6.6] - 2026-06-12

### Added

- Quick filter (`Ctrl-S`) in the search results panel

### Changed

- A tab whose directory disappeared now reopens at the nearest existing ancestor or the home directory when the whole drive is gone
- "Delete to Recycle Bin" on a system without a usable trash now asks for a permanent delete

### Fixed

- Extracting an `.iso` image produced zero-filled files instead of the real content
- Moving a symbolic link to a directory now moves the link itself instead of draining the linked directory's contents

## [0.6.4] - 2026-06-11

### Added

- Speed search (type to find, with match highlighting) in the search results panel

## [0.6.3] - 2026-06-10

### Changed

- Improved UX of the Search dialog

## [0.6.2] - 2026-06-09

### Added

- Inode column (Unix only, hidden by default — enable it in Settings)

## [0.6.1] - 2026-06-08

### Added

- Optionally create hardlinks

### Fixed

- `Alt-F6` button is now visible on the command bar

## [0.6.0] - 2026-06-05

### Added

- Symbolic link support (also, create them with `Alt+F6`)

### Changed

- Improved thumbnails generation

## [0.5.21] - 2026-06-04

### Added

- Read support for RAR archives (`.rar`, `.cbr`)

## [0.5.20] - 2026-06-03

### Added

- Context menu for the Favorites

## [0.5.19] - 2026-06-02

### Added

- Support Python `.whl` (wheel) and `.egg` packages as browsable archives

## [0.5.18] - 2026-05-29

### Added

- Open `.iso` disc images (ISO 9660 and UDF) as browsable archives (read-only)

## [0.5.16] - 2026-05-28

### Added

- Search by the setuid/setgid/sticky bits (Linux and macOS)

## [0.5.15] - 2026-05-27

### Added

- Show setuid/setgid/sticky bits in the permissions string (`ls`-style) on Linux and macOS

## [0.5.14] - 2026-05-26

### Added

- Color rules can now match on created/modified date, owner, group, and permissions
- Support Quake / Quake 2 `.pak` files as archives
- Support Quake 3 `.pk3` files as ZIP archives

## [0.5.13] - 2026-05-22

### Added

- Support more OOXML and OpenDocument variants as archives
- Add the `User Manual` menu item

## [0.5.12] - 2026-05-21

### Added

- Readonly support for `.rpm` files as archives

## [0.5.11] - 2026-05-20

### Added

- `Refresh` action in the tab context menu

## [0.5.10] - 2026-05-19

### Added

- Support Chrome (`.crx`, read-only) and Firefox (`.xpi`) extensions as browsable archives

## [0.5.9] - 2026-05-16

### Added

- Various selection actions

## [0.5.8] - 2026-05-15

### Added

- `Open in Explorer` action for tabs

## [0.5.7] - 2026-05-15

### Added

- Copy As CSV and JSON actions

## [0.5.6] - 2026-05-13

### Added

- Recognize ZIP-based document, eBook, and package formats as browsable archives: Office Open XML
  (`.docx`, `.xlsx`, `.pptx`), OpenDocument (`.odt`, `.ods`, `.odp`, `.odg`), eBooks (`.epub`),
  comic-book archives (`.cbz`), and NuGet packages (`.nupkg`)

## [0.5.5] - 2026-05-12

### Added

- Configurable datetime and file size formats

## [0.5.4] - 2026-05-11

### Added

- Properties / Get Info context menu
- More overwrite options for `Copy` and `Move` actions

### Fixed

- Improved macOS keys support
- Improved handling of 7zip archives

## [0.5.3] - 2026-05-08

### Changed

- Thumbnail size is now configurable
- Improved thumbnail quality

## [0.5.2] - 2026-04-27

### Added

- `Extract to Subdir` action
- `Shift-F2` is now a default shortcut for extracting files
- `Back to Root` action (`Ctrl-\`) to navigate to the root of the current filesystem or archive

### Fixed

- Improved directory cache behavior

## [0.5.1] - 2026-04-24

### Added

- Vertical and Single-panel layouts

## [0.5.0] - 2026-04-23

### Changed

- Project directory colors are now fully customizable

## [0.4.13] - 2026-04-22

### Changed

- Improved Multi-Rename tool

## [0.4.12] - 2026-04-21

### Added

- Multi-Rename tool (`Ctrl+M`) with single-level undo (`Ctrl+Shift+M`)
- Support `.aar` files as archives

## [0.4.11] - 2026-04-20

### Added

- Reopen closed tab action (`Ctrl+Shift+T`), per-panel closed-tab history

### Changed

- Improved column width calculation

### Fixed

- Fixed resizing cursor for the table column headers
- Drive selector no longer steals focus when switching tabs

## [0.4.10] - 2026-04-17

### Added

- Duplicate tab action
- Close duplicate tabs action
- Option to delete to Recycle Bin

### Changed

- Improved Copy/Move dialogs
- Improved cursor movement
- Reworked theme configuration UI

### Fixed

- Restoring tab view mode

## [0.4.9] - 2026-04-16

### Added

- Search by permissions
- Search filter by file/directory

### Changed

- Selection logic mimics existing dual-pane file managers

## [0.4.8] - 2026-04-15

### Added

- Speed search in file panels (just start typing)

### Changed

- The standard delete dialog is used for files in the project directory
- Split files by 1 MB by default

### Fixed

- Stale cache issues 😭

## [0.4.7] - 2026-04-14

### Added

- Copy as hash actions

### Fixed

- Stale cache issues

## [0.4.6] - 2026-04-13

### Added

- Search by file content
- Open and modify `.apkg` files (Anki decks)

### Fixed

- Drag'n'drop now works for every view mode
- Selection with SPACE and INSERT works for list and thumbnail view modes

## [0.4.5] - 2026-04-10

### Added

- Save filename search history

### Fixed

- Improved directory listing times
- Show an error notification when a directory cannot be listed (e.g., access denied)

## [0.4.4] - 2026-04-09

### Added

- Search by user and group

### Changed

- Improved search UI

### Fixed

- Default column width now is applied correctly

## [0.4.3] - 2026-04-08

### Added

- User and Group columns (hidden on Windows by default)
- drive free space dialog

## [0.4.2] - 2026-04-07

### Added

- open and modify `.deb` files (thanks to `ar` and `xz` archives support)
- open and modify `.apk` files as archives

### Fixed

- some `.zip` archives failed to open

## [0.4.1] - 2026-04-02

### Added

- Panel path input now has a context menu
- About dialog

### Changed

- Don't restart the IDE after plugin installation/update

### Fixed

- Focus bugs

## [0.4.0] - 2026-04-01

### Added

- Initial themes support
- Labels for the drives on Windows

## [0.3.2] - 2026-03-29

### Added

- Copy file or directory name, path, and parent to the clipboard from the context menu
- `Search in Directory` for tabs

### Changed

- Switch to the same directory as the opposite panel when selecting a drive if the drives are the same

### Fixed

- Fix renaming a file while it is being edited

## [0.3.1] - 2026-03-27

### Fixed

- Fix the issue with the `Rename` action

## [0.3.0] - 2026-03-27

### Added

- Thumbnail view mode
- periodically update drive selector
- add a user's home to the drive selector on Windows
- add Open in -> Turtle Commander action for Project files
- calculate the directory size on its selection
- make all UI elements configurable
- split and combine files

## [0.2.1] - 2026-03-26

### Added

- Hotkeys (Ctrl-1..9) and optional colors to favorite directories
- Quick filter (Ctrl-S) for the directory list
- Open in Terminal
- Option to sort directories together with files
- `.tar.gz` archives creation
- edit files inside archives and even nested archives

### Changed

- Rename now uses Shift-F6 hotkey by default
- The minimal IntelliJ version is now 2025.3

## [0.1.0] - 2026-03-23

### Added

- Initial release
