/**
 * The whole of this client's i18n: a hand-rolled dictionary and one lookup function. No library
 * — there is exactly one thing to do, pick a locale and substitute strings, and a runtime with
 * plural rules, ICU message syntax and a loader is machinery bought for a problem this app does
 * not have.
 *
 * `en` is the source of truth for what a key IS — `Key` is derived from it, so a dictionary
 * missing a translation or carrying a stray key is a compile error, not a silent fallback.
 */

const en = {
	// Pairing
	pairing_lede:
		"Link this browser to your account. Open Skein on your phone, go to Settings › Devices, and scan this code — or type it in.",
	pairing_preparing: "Preparing…",
	pairing_expires_in: "Expires in {time}",
	pairing_waiting: "Waiting for your phone to confirm…",
	pairing_expired: "That code has expired.",
	call_incoming: "{name} is calling…",
	call_incoming_video: "{name} is video calling…",
	call_answer: "Answer",
	call_decline: "Decline",
	call_connecting: "Connecting…",
	call_active_with: "In call with {name}",
	call_hang_up: "Hang up",
	call_ended_completed: "Call ended",
	call_ended_declined: "Call declined",
	call_ended_missed: "Missed call",
	call_ended_cancelled: "Call cancelled",
	call_ended_busy: "Busy",
	call_ended_failed: "Call failed",
	call_relay_unavailable:
		"Relay unavailable — your IP would have been exposed, so the call was not placed", // call_ended_relay_unavailable
	call_dismiss: "Dismiss",
	pairing_new_code: "Show a new code",
	pairing_failed: "Could not start pairing.",
	pairing_try_again: "Try again",

	welcome_search_title: "Find anything you have ever said", // welcome_search_title
	welcome_search_body:
		"Search every message, not just the recent ones. Narrow it down with from:, in:, has:link and before: when you know roughly where to look.", // welcome_search_body
	welcome_threads_title: "Replies that do not bury the room", // welcome_threads_title
	welcome_threads_body:
		"Reply to any message and the conversation branches off. The group chat keeps moving, and the side conversation is still there when you want it.", // welcome_threads_body
	welcome_organise_title: "Built for two hundred conversations, not twenty", // welcome_organise_title
	welcome_organise_body:
		"Folders, pins, stars and locked chats, so the list still makes sense when it is long.", // welcome_organise_body
	/** The panels describe the phone app, so the browser says what it does not have. */
	intro_note:
		"In the phone app. The browser shows the same chats, without message search, threads or locked chats.",
	/** Names the landmark the three panels sit in, so a screen reader announces the region as
	 *  something other than an unlabelled complementary block. It describes the panels; it
	 *  claims nothing. */
	intro_aria: "What Skein is for",
	privacy_policy: "Privacy Policy",
	policy_updated: "We've updated our {policy}",
	policy_notice_dismiss: "Dismiss",

	// Chat list
	chat_list_aria: "Conversations",
	chat_list_back: "Back",
	chat_list_archived_count: "Archived ({count})",
	chat_list_archived: "Archived",
	filter_chats: "Filter chats",
	nothing_here_yet: "Nothing here yet.",
	pinned: "Pinned",
	saved_messages: "Saved messages",
	conversation_fallback: "Conversation",
	group_fallback: "Group",

	// Chat-list previews — one line per marker in the `last_message_preview` namespace. They
	// live here rather than beside the map that uses them because the server writes a
	// language-neutral marker *precisely so* that the reading client picks the words; a table
	// of pre-rendered English in `ui/preview.ts` was the one place in this client that ignored
	// the reader's language.
	preview_voice: "🎤 Voice message",
	preview_image: "📷 Photo",
	preview_video: "🎞 Video",
	preview_document: "📄 Document",
	preview_contact: "👤 Contact",
	preview_location: "📍 Location",
	preview_sticker: "🩵 Sticker",
	preview_gif: "GIF",
	preview_group_created: "Group created",
	preview_member_added: "Member added",
	preview_member_removed: "Member removed",
	preview_member_left: "Member left",
	preview_member_promoted: "New admin",
	preview_member_demoted: "Admin removed",
	preview_title_changed: "Group name changed",
	preview_avatar_changed: "Group photo changed",
	preview_timer_changed: "Disappearing messages changed",
	preview_member_joined: "Member joined",
	preview_description_changed: "Group description changed",
	preview_permissions_changed: "Group settings changed",
	preview_event_fallback: "Conversation updated",

	system_event: "Conversation updated",
	system_someone: "Someone",
	system_member_added: "{name} added {target}",
	system_member_removed: "{name} removed {target}",
	system_member_left: "{name} left",
	system_member_joined: "{name} joined via invite link",
	system_member_promoted: "{name} made {target} an admin",
	system_member_demoted: "{name} removed {target} as an admin",
	system_now_admin: "{name} is now an admin",
	system_no_longer_admin: "{name} is no longer an admin",
	system_group_created: "{name} created the group",
	system_group_created_named: '{name} created "{title}"',
	system_title_changed: "{name} changed the group name",
	system_title_changed_named: '{name} changed the name to "{title}"',
	system_avatar_changed: "{name} changed the group photo",
	system_description_changed: "{name} changed the group description",
	system_timer_off: "{name} turned off disappearing messages",
	system_timer_on: "{name} turned on disappearing messages",
	system_timer_on_for: "{name} set messages to disappear after {duration}",
	system_24_hours: "24 hours",
	system_days: "{n} days",
	system_hours: "{n} hours",
	system_permissions_changed: "{name} changed the group settings",
	system_send_all: "{name} allowed all members to send messages",
	system_send_admins: "{name} allowed only admins to send messages",
	system_edit_all: "{name} allowed all members to edit group info",
	system_edit_admins: "{name} allowed only admins to edit group info",

	// Conversation
	today: "Today",
	yesterday: "Yesterday",
	typing_indicator: "typing…",
	members_count: "{count} members",
	online: "online",
	last_seen: "last seen {time}",
	back_to_chats: "Back to chats",
	attachment_fallback: "Attachment",
	message_deleted: "This message was deleted",
	someone_fallback: "Someone",
	reply: "Reply",
	react: "React",
	// The per-message `⋯` beside the bubble: its accessible name.
	message_actions: "Message actions",
	edit: "Edit",
	delete: "Delete",
	retry: "Retry",
	remove: "Remove",
	edited: "edited",
	reaction_emoji_aria: "Reaction emoji",
	clear: "Clear",
	poll_one_vote: "1 vote",
	poll_votes: "{n} votes",
	poll_closed: "Closed",
	poll_multi: "Choose more than one",
	poll_new: "New poll",
	poll_question: "Question",
	poll_option: "Option {n}",
	poll_allow_multiple: "Allow more than one choice",
	poll_create: "Create",
	sticker_new: "Sticker",
	sticker_empty: "No sticker packs yet",
	sticker_label: "Sticker",
	sticker_label_named: "Sticker: {emoji}",
	gif_play: "Play animation",
	cancel: "Cancel",
	not_sent: "Not sent",
	sending: "Sending",

	// Contact and location cards. `contact_card_unknown` is the Android client's own fallback,
	// word for word, for a card whose subject carries neither a display name nor a handle.
	contact_card_unknown: "Contact",
	contact_open_chat: "Open chat",

	// Pins — the Android client's three strings verbatim, because the menu item and the bar
	// say the same thing on both. `pin_jump` and `pinned_marker` have no phone counterpart:
	// the phone's bar is a tappable row and its marker is the bar itself, while a browser
	// needs an accessible name on the button and on the transcript's glyph.
	action_pin: "Pin",
	action_unpin: "Unpin",
	pin_bar_attachment: "Pinned attachment",
	pin_jump: "Go to the pinned message",
	pinned_marker: "Pinned",

	// The disappearing timer — the Android sheet's strings verbatim, so the two clients say
	// the same thing about the same setting.
	action_disappearing: "Disappearing messages",
	disappear_off: "Off",
	disappear_24h: "24 hours",
	disappear_7d: "7 days",
	disappear_90d: "90 days",
	disappear_note:
		"New messages in this chat will be deleted for everyone after the selected time. The transcript records every change.",
	// Two labels and not one, because the glyph means two different things in the two places
	// it is drawn: on the header it is a fact about the CONVERSATION's setting, on a bubble it
	// is a fact about THAT message. Android draws both glyphs with no description at all, so
	// this pair is the browser's own — a screen reader announcing "hourglass" twice with
	// different meanings would be worse than either wording.
	disappear_badge: "Disappearing messages are on",
	disappear_message: "This message will disappear",
	more_options: "More",

	// Composer
	replying_to: "Replying to",
	editing_label: "Editing",
	cancel_x: "Cancel {label}",
	refusal_too_large: "Too large to send (max {cap} MB).",
	refusal_unsupported: "Send videos and voice notes from the phone.",
	refusal_undecodable: "This file could not be prepared.",
	edit_your_message: "Edit your message",
	message_placeholder: "Message",
	attach_a_file: "Attach a file",
	save: "Save",
	send: "Send",
	composer_hint: "Enter to send · Shift+Enter for a new line",
	char_count: "{length} of {max} characters",
	// The format bar. Four names for four styles, and a name for the group so a screen reader
	// says what the buttons belong to instead of reading "B, I, S, M" out of nowhere. The
	// glyphs on the buttons are drawn in the style they apply, so the accessible name is the
	// only place the style is ever spelled out in words.
	format_bar: "Formatting",
	format_bold: "Bold",
	format_italic: "Italic",
	format_strike: "Strikethrough",
	format_mono: "Monospace",
	// What stands where the composer stands in an announcement group. The Android string
	// `composer_admins_only` verbatim, in both languages — the two clients must not word one
	// room's one rule two ways.
	composer_admins_only: "Only admins can send messages",

	// Media
	no_longer_stored: "No longer stored",
	sending_ellipsis: "Sending…",
	downloading_ellipsis: "Downloading…",
	download: "Download",

	/*
	 * Settings.
	 *
	 * Every key whose text exists on the phone carries the Android string VERBATIM, in both
	 * languages, because the two clients present one settings tree and a user who learns it on
	 * the handset must read the same words in the browser. The Android source for each is named
	 * beside it where the name is not obvious; a key with no counterpart says so and says why
	 * the browser needs wording of its own.
	 */
	settings: "Settings", // Res.string.settings
	settings_profile: "Profile", // section_profile
	settings_starred: "Starred messages", // starred_messages
	settings_notifications: "Notifications", // section_notifications
	settings_privacy: "Privacy", // section_privacy
	settings_devices: "Linked devices",
	settings_devices_count: "Linked devices ({count})",
	settings_help: "Help",
	settings_sign_out: "Sign out", // action_sign_out
	// The one thing every write on this pane can fail with. The server's own message is not
	// shown: it is English prose from a validator, and the page is asserting something simpler
	// — the switch went back because the change did not take.
	settings_write_failed: "That didn't save. Try again.",
	settings_back: "Back",
	settings_saving: "Saving…",
	settings_confirm: "Confirm",

	/*
	 * Account deletion. Every key here is the Android string verbatim, under the same name,
	 * except `settings_desc_delete_account`, which only Android's hub draws and is deliberately
	 * absent from this dictionary. The web writes `{username}` in
	 * `delete_account_confirm_prompt` where Android writes `%1$s` — this dictionary's own
	 * placeholder syntax, `t`'s `{name}` substitution.
	 */
	deleted_account: "Deleted account",
	settings_delete_account: "Delete account",
	delete_account_confirm_title: "Delete your account?",
	delete_account_confirm_gone:
		"This can't be undone. You'll be signed out everywhere. Your name, photo, About text and email are removed, along with your saved messages and your status.",
	delete_account_confirm_stays:
		"Messages you've sent to other people stay in their chats, shown as from a deleted account. Your username stays reserved, so nobody else can take it.",
	delete_account_confirm_export:
		"To keep a copy of a chat, use Export chat on your phone first.",
	delete_account_confirm_prompt: "Type your username, {username}, to confirm.",
	delete_account_failed:
		"Your account wasn't deleted. Check your connection and try again.",

	// Profile. `50` and `140` are the server's bounds; the counter is a courtesy that stops a
	// user typing a paragraph the request will refuse, not a second validator.
	profile_display_name: "Display name",
	profile_about: "About", // placeholder_about
	profile_change_photo: "Change photo",
	profile_remove_photo: "Remove photo",

	// Privacy
	privacy_read_receipts: "Read receipts", // read_receipts
	privacy_read_receipts_note:
		"If turned off, you won't see read receipts from other people either. Group chats are not affected.", // read_receipts_note
	privacy_last_seen: "Last seen and online", // last_seen_and_online
	privacy_last_seen_note:
		"If you choose Nobody, people you chat with can't see when you were last around — and you won't be able to see theirs either.", // presence_visibility_note
	privacy_everyone: "People you chat with", // presence_everyone
	privacy_nobody: "Nobody", // presence_nobody
	privacy_calls: "Calls", // section_calls
	privacy_force_relay: "Protect my IP in calls", // force_relay_title
	privacy_force_relay_note:
		"Every call goes through Skein's relay, so the other person never sees your IP address — slightly slower to connect.", // force_relay_note
	privacy_two_step_pin: "Two-step PIN", // section_two_step_pin
	privacy_blocked: "Blocked contacts",
	privacy_blocked_count: "Blocked contacts ({count})",
	privacy_on: "On", // two_step_on
	privacy_off: "Off", // two_step_off

	/*
	 * The PIN page. The note is Android's `two_step_pin_note` verbatim, which is the
	 * SETTINGS-side copy: it says what the PIN protects (the next sign-in on a new device) and
	 * that there is no recovery, which is the one warning a user gets before arming it.
	 * `auth_pin_notice` is the sign-in prompt's wording and describes a different moment — this
	 * page never asks for the PIN in order to let anybody in.
	 */
	pin_title: "Ask for a PIN on new devices", // two_step_pin_title
	pin_note:
		"A six-digit PIN that a new device must enter after the emailed code. There is no way to recover it — forget it and you can't sign in on a new device.",
	pin_label: "Six-digit PIN", // label_six_digit_pin
	pin_confirm_label: "Enter it again",
	pin_set: "Set PIN", // action_set_pin
	pin_change: "Change PIN", // action_change_pin
	pin_turn_off: "Turn off PIN", // action_turn_off_pin
	pin_invalid: "Enter exactly six digits.", // pin_invalid_six_digits
	// No Android counterpart: the phone's two fields are one dialog that compares them, and
	// the browser needs a message on the page rather than in a dialog.
	pin_mismatch: "Those two PINs are different.",
	pin_turn_off_confirm:
		"Turn the PIN off? New devices will stop being asked for it.",

	// Blocked contacts
	blocked_empty: "You haven't blocked anyone.", // privacy_not_blocked_anyone
	blocked_unblock: "Unblock", // action_unblock

	// Devices
	devices_this_browser: "This browser", // tag_this_device, worded for the browser
	devices_revoke: "Revoke", // action_revoke
	devices_last_seen: "last seen {time}", // last_seen_at
	devices_last_seen_unknown: "last seen unknown", // last_seen_unknown
	devices_revoke_confirm:
		"Revoke this device? It stops being able to read your messages.",
	// The sign-out confirmation says what the phone's does not have to: on the web, signing
	// out revokes THIS device, so the browser's local copy of the account goes with it.
	devices_sign_out_confirm:
		"Sign out of this browser? Its copy of your conversations is deleted here.",

	/* A read that failed, as against `settings_write_failed`'s write. */
	settings_read_failed: "Couldn't load this. Close and reopen to try again.",

	starred_title: "Starred", // starred
	// Android's `starred_empty` with its gesture changed: the phone says "long-press a
	// message", and a browser has no long-press. The sentence is otherwise the phone's.
	starred_empty:
		"Nothing starred yet. Choose Star on a message to keep it here.",
	starred_more: "Show more",
	// The unlanded jump. No phone counterpart: Android's Starred row opens the conversation
	// through the same navigation a chat-list row uses and its transcript pages backwards on
	// scroll, so it has never needed to say this. The browser holds only what it has synced,
	// and a tapped row that scrolled nowhere and said nothing was the failure.
	starred_not_held: "Older message — scroll up to load it",
	action_star: "Star",
	action_unstar: "Unstar",
	// The transcript's glyph needs an accessible name, exactly as `pinned_marker` does; the
	// phone's marker is a bare ★ with no description, so this pair is the browser's own.
	starred_marker: "Starred",

	/*
	 * Notifications. Every string with a phone counterpart carries it verbatim except where
	 * the phone says "this device" and the browser must say "this browser". `notify_enable`,
	 * `notify_blocked` and `notify_unsupported` have no counterpart at all: the phone's
	 * permission is granted by the operating system before the app draws anything, while the
	 * browser's is granted from this very switch.
	 */
	notify_enable: "Show notifications in this browser",
	notify_blocked:
		"Notifications are blocked for this site in your browser's settings.",
	notify_unsupported: "This browser can't show notifications.",
	notify_pause_all: "Pause all notifications in this browser", // notifications_pause_all
	notify_paused: "Notifications paused", // notifications_paused
	notify_paused_until: "until {time}", // notifications_paused_until
	notify_resume: "Resume", // action_resume
	notify_still_arrive: "Messages still arrive and stay unread while paused.", // notifications_still_arrive
	notify_pause_1h: "1 hour", // pause_1_hour
	notify_pause_8h: "8 hours", // pause_8_hours
	notify_pause_24h: "24 hours", // pause_24_hours

	// Help. All five of the report's strings are Android's verbatim — the two clients post to
	// one endpoint and must describe it the same way.
	help_version: "Version", // help_version
	help_report_problem: "Report a problem", // help_report_problem
	help_report_note:
		"Tell us what went wrong. The report carries the app version and a few timings from this device — never your messages.", // help_report_note
	help_report_placeholder: "What happened?", // help_report_placeholder
	help_send_report: "Send report", // action_send_report
	help_report_sent: "Report sent. Quote {id} if you get in touch.", // help_report_sent

	help_acknowledgements_title: "Acknowledgements", // section heading
	help_acknowledgements_licence_link: "Licence", // help_acknowledgements_licence_link
	help_acknowledgements_empty: "Nothing to acknowledge yet.", // the catalog read failed or is empty

	/*
	 * Chat info, the row menu and the folder strip.
	 *
	 * Every key whose text exists on the phone carries the Android string VERBATIM, in both
	 * languages, and names its source beside it: the two clients present one conversation tree
	 * and a user who learns it on the handset must read the same words in the browser. A key
	 * with no counterpart says so and says why the browser needs wording of its own — usually
	 * because the phone expresses the same thing with a gesture or an icon a browser has not
	 * got.
	 */
	chat_info: "Chat info", // No counterpart: the phone reaches this screen by tapping the
	// header and its title is the member count, which is wrong for a DM.
	back_to_chat: "Back to the chat",
	chat_this_chat: "This chat",
	// The three per-chat toggles are STATES here and VERBS in the row menu below, because a
	// checkbox says what is so and a menu item says what will happen. Same setting, same
	// functions, two grammars — each right for its own control.
	chat_muted: "Muted",
	chat_pinned: "Pinned",
	chat_archived: "Archived",
	// The chat-list row's mark, which needs an accessible name for `pinned`'s reason: an
	// aria-label on a role-less span is ignored, and the bell would be a silent glyph.
	muted: "Muted",
	action_mute: "Mute", // action_mute
	action_unmute: "Unmute", // action_unmute
	action_archive: "Archive", // action_archive
	action_unarchive: "Unarchive", // action_unarchive
	action_move_to_folder: "Move to folder", // action_move_to_folder
	action_mark_unread: "Mark as unread", // action_mark_unread
	action_mark_read: "Mark as read", // action_mark_read
	cd_marked_unread: "Marked as unread", // cd_marked_unread
	mute_dialog_title: "Mute notifications for…", // mute_dialog_title
	mute_8_hours: "8 hours", // mute_8_hours
	mute_1_week: "1 week", // mute_1_week
	mute_always: "Always", // mute_always
	folders: "Folders",
	folder: "Folder",
	folder_all: "All",
	folder_none: "None", // folder_none

	// Blocking from the chat. Both strings are Android's, because the sentence a user reads
	// before blocking somebody must not differ between their own two clients.
	block: "Block", // action_block
	block_confirm_title: "Block {name}?", // block_confirm_title
	block_confirm_body:
		"You and they will no longer be able to send each other messages in this chat. Groups you're both in are not affected.", // block_confirm_body

	// The group's shared settings
	group_name: "Group name", // placeholder_group_name
	group_description: "Description", // label_group_description
	group_description_placeholder: "Add a group description", // placeholder_group_description
	group_no_description: "No description", // empty_group_description
	group_members: "Members",
	group_add_member: "Add someone",
	username_handle: "@username", // label_username_handle
	add: "Add", // add
	group_admin_tag: "Admin", // tag_admin
	group_promote: "Promote", // action_promote
	group_demote: "Demote", // action_demote
	// No counterpart: the phone removes a member with an icon button and no confirmation. A
	// browser's click is cheaper than a tap on a small target beside a name, and this is the
	// one control here that takes something away from somebody else irreversibly.
	group_remove_confirm: "Remove {name} from the group?",
	group_permissions: "Permissions", // section_permissions
	group_permission_send: "Send messages", // permission_send_messages
	group_permission_edit_info: "Edit group info", // permission_edit_group_info
	group_permission_all: "All members", // permission_all_members
	group_permission_admins: "Admins only", // permission_admins_only
	group_leave: "Leave group", // action_leave_group
	// No counterpart: the phone leaves without confirming. The sentence says the part a user
	// cannot see — that the conversation goes from every one of their devices.
	group_leave_confirm:
		"Leave this group? It disappears from all your devices, and you'll need a new invite to come back.",

	invite_link: "Invite link", // section_invite_link
	invite_link_note:
		"Anyone with this link can join the group. Reset it and the old link stops working.", // invite_link_note
	invite_show: "Show invite link", // action_show_invite_link
	invite_none: "No invite link", // invite_link_none
	invite_create: "Create link", // action_create_invite_link
	invite_reset: "Reset link", // action_reset_invite_link
	invite_revoke: "Revoke link", // action_revoke_invite_link
	copy: "Copy", // action_copy
	// No counterpart: the phone shows a toast, and this client draws none — the button says
	// what happened and goes back on the next action.
	copied: "Copied",
	/*
	 * No counterpart either, and it exists because the clipboard's REFUSAL had been borrowing a
	 * sentence about something else.
	 *
	 * `navigator.clipboard.writeText` rejects on an insecure origin, inside some embedded
	 * webviews, and in Firefox and Safari when the document is not focused — the object itself
	 * is present, so the `?.` guard does not short-circuit. Both places that offer Copy routed
	 * that rejection into their pane's write-refused flag, so a reader who had just saved their
	 * display name successfully was told "That didn't save. Try again." about a save that never
	 * happened, and re-submitted it.
	 */
	copy_failed: "Couldn't copy. Select the link and copy it.",

	/*
	 * Joining by link. Five of the six are the Android dialog's strings verbatim, because the
	 * two clients read the same link and must refuse it in the same words — and the two
	 * refusals stay two refusals for the phone's reason: a dead code and a dropped connection
	 * ask the reader for different things.
	 */
	// No counterpart: the phone's `+` is a floating button that opens a sheet of things to
	// start, and a browser needs an accessible name on the control rather than on the sheet.
	menu_new: "New",
	join_link_title: "Join with link", // join_link_title
	join_link_label: "Invite link or code", // label_invite_link
	join_link_invalid: "That link didn't work. Check it, or ask for a new one.", // join_link_invalid
	join_link_failed: "Couldn't join. Check your connection and try again.", // join_link_failed
	join_with_link: "Join with link", // action_join_with_link
	join_group: "Join group", // action_join_group

	/*
	 * Composing a contact card and a location. Four of the five are Android's, including the
	 * refusal — a reader who denied the browser's prompt is told the same thing the phone
	 * tells a reader who denied its permission, because it is the same situation with a
	 * different dialog in front of it.
	 */
	attach_contact: "Contact", // attach_contact
	attach_location: "Location", // attach_location
	location_refused: "Location unavailable — check the permission and try again", // location_refused
	contact_picker_title: "Share a contact", // contact_picker_title
	// No counterpart: the phone's picker opens on an empty column and says nothing, which is a
	// control that looks broken. A browser that has synchronised once and knows nobody is a
	// real state — a fresh pairing before the first delta — and it deserves a sentence.
	contact_picker_empty: "Nobody to share yet.",

	/*
	 * Status.
	 *
	 * The first thirteen are Android's `story_*` verbatim — the two clients render one snapshot
	 * and post to one endpoint, so a status must be described in the same words on both.
	 * `story_viewers_count` is the phone's `%1$d views` in this dictionary's own placeholder
	 * syntax.
	 */
	story_mine: "My status", // story_mine
	story_compose_title: "New status", // story_compose_title
	story_text_hint: "Type a status", // story_text_hint
	story_pick_photo: "Photo", // story_pick_photo
	story_post: "Post", // story_post
	story_photo_ready: "Photo selected — add a caption if you like", // story_photo_ready
	story_caption_hint: "Caption (optional)", // story_caption_hint
	story_viewers_title: "Viewed by", // story_viewers_title
	story_viewers_count: "{count} views", // story_viewers_count
	story_viewers_loading: "Loading…", // story_viewers_loading
	story_viewers_none: "No views yet", // story_viewers_none
	story_post_failed: "Could not post — check your connection and try again", // story_post_failed
	story_video_refused: "Status supports photos only for now", // story_video_refused
	story_previous: "Previous status",
	story_next: "Next status",
	story_pause: "Pause",
	story_play: "Play",
	story_close: "Close",
	story_delete_confirm: "Delete this status?",
	story_palette_n: "Colour {n}",

	/*
	 * Handles: the reader's own link and its QR, and the preview a link or a typed handle
	 * opens.
	 */
	my_link_and_qr: "My link and QR", // my_link_and_qr
	cd_my_qr: "QR code for your profile link", // cd_my_qr
	// No counterpart: the phone finds people through a camera and an add field, and a browser
	// with neither needs one entry that says what it is for. It names the `+` menu's row and
	// the button under the field, because they are one act begun and finished.
	find_someone: "Find someone",
	user_preview_title: "Profile", // user_preview_title
	// The lookup's own 404, said as it means. Deliberately NOT "this user does not exist": the
	// endpoint answers the same refusal for a provisional account, and the client is not the
	// oracle that tells the two apart.
	user_preview_missing: "No one by that name", // user_preview_missing
	// NOT the same sentence as `user_preview_missing`, and the difference is the point: that
	// 404 is an answer about a person, this is the admission that we never got one. Said this
	// way the reader retries instead of concluding that the handle they were given is wrong.
	user_preview_unreachable:
		"Couldn't load this profile. Check your connection and try again.", // user_preview_unreachable
	user_preview_failed:
		"Couldn't open the chat. Check your connection and try again.", // user_preview_failed
	// `message` alone would collide with the noun this client uses everywhere for a message in
	// a transcript; this key is the verb on a button.
	message_action: "Message", // action_message

	/*
	 * Message requests and reporting.
	 *
	 * The seven that describe a REQUEST are worded as the Android client words them, because a
	 * message request is the one state in this product where a stranger's first contact is
	 * being explained to somebody — and an explanation that differs between a person's two
	 * clients is an explanation neither of them trusts.
	 */
	requests: "Requests",
	requests_empty: "No requests.",
	request_wants_to_message: "wants to send you messages",
	request_accept: "Accept",
	request_pending: "They haven't accepted your request yet",
	report: "Report",
	report_user: "Report {name}",
	report_reason: "Why are you reporting this?",
	report_reason_spam: "Spam",
	report_reason_harassment: "Harassment",
	report_reason_other: "Something else",
	report_note_label: "Add a note (optional)",
	report_send: "Report",
	report_sent: "Reported. Quote {id} if you get in touch.",
	report_failed: "That report didn't go through. Try again.",
	report_block_offer: "Block {name} too?",
	report_not_now: "Not now",
	report_blocked: "{name} is blocked.",
	report_done: "Done",

	// App shell
	choose_a_conversation: "Choose a conversation.",
} as const;

/**
 * Exported so a lookup TABLE can be typed by it — `ui/preview.ts` maps wire markers to keys,
 * and a `Record<string, string>` there would let a typo ship as a missing translation.
 */
export type Key = keyof typeof en;

const hi: Record<Key, string> = {
	// Pairing
	pairing_lede:
		"अपने अकाउंट से इस ब्राउज़र को लिंक करें। अपने फ़ोन में Skein खोलें, सेटिंग्स › डिवाइस में जाएं, और यह कोड स्कैन करें — या इसे टाइप करें।",
	pairing_preparing: "तैयार किया जा रहा है…",
	pairing_expires_in: "{time} में समाप्त हो जाएगा",
	pairing_waiting: "आपके फ़ोन से पुष्टि का इंतज़ार है…",
	pairing_expired: "वह कोड एक्सपायर हो चुका है।",
	call_incoming: "{name} कॉल कर रहे हैं…",
	call_incoming_video: "{name} वीडियो कॉल कर रहे हैं…",
	call_answer: "उठाएं",
	call_decline: "काटें",
	call_connecting: "कनेक्ट हो रहा है…",
	call_active_with: "{name} के साथ कॉल पर",
	call_hang_up: "कॉल समाप्त करें",
	call_ended_completed: "कॉल समाप्त हुई",
	call_ended_declined: "कॉल काट दी गई",
	call_ended_missed: "मिस्ड कॉल",
	call_ended_cancelled: "कॉल रद्द की गई",
	call_ended_busy: "व्यस्त",
	call_ended_failed: "कॉल विफल रही",
	call_relay_unavailable:
		"रिले उपलब्ध नहीं — आपका IP पता उजागर हो जाता, इसलिए कॉल नहीं की गई",
	call_dismiss: "हटाएं",
	pairing_new_code: "नया कोड दिखाएं",
	pairing_failed: "पेयरिंग शुरू नहीं हो सकी।",
	pairing_try_again: "फिर कोशिश करें",

	// The introduction, transcribed from the same change's `strings-hi.xml` so the two clients
	// read identically to a Hindi reader.
	welcome_search_title: "जो कुछ आपने कभी कहा, वह खोजें",
	welcome_search_body:
		"हर मैसेज में खोजें, सिर्फ़ हाल के मैसेज में नहीं। from:, in:, has:link और before: से खोज को सीमित करें, जब आपको मोटे तौर पर पता हो कि कहाँ देखना है।",
	welcome_threads_title: "जवाब जो बातचीत को दबाते नहीं",
	welcome_threads_body:
		"किसी भी मैसेज का जवाब दें और बातचीत अलग शाखा बन जाती है। ग्रुप चैट चलती रहती है, और वह अलग बातचीत तब भी मौजूद रहती है जब आपको उसकी ज़रूरत हो।",
	welcome_organise_title: "दो सौ बातचीत के लिए बना, बीस के लिए नहीं",
	welcome_organise_body:
		"फ़ोल्डर, पिन, स्टार और लॉक की गई चैट, ताकि सूची लंबी होने पर भी समझ में आती रहे।",
	intro_note:
		"फ़ोन ऐप में। ब्राउज़र में वही चैट दिखती हैं, पर मैसेज खोज, थ्रेड और लॉक की गई चैट नहीं।",
	intro_aria: "Skein किस काम के लिए है",
	privacy_policy: "प्राइवेसी पॉलिसी",
	policy_updated: "हमने अपनी {policy} अपडेट की है",
	policy_notice_dismiss: "बंद करें",

	// Chat list
	chat_list_aria: "चैट्स",
	chat_list_back: "वापस",
	chat_list_archived_count: "आर्काइव ({count})",
	chat_list_archived: "आर्काइव",
	filter_chats: "चैट्स फ़िल्टर करें",
	nothing_here_yet: "अभी यहां कुछ नहीं है।",
	pinned: "पिन की गई",
	saved_messages: "सेव्ड मैसेज",
	conversation_fallback: "बातचीत",
	group_fallback: "ग्रुप",

	// Chat-list previews
	preview_voice: "🎤 वॉयस मैसेज",
	preview_image: "📷 फ़ोटो",
	preview_video: "🎞 वीडियो",
	preview_document: "📄 डॉक्यूमेंट",
	preview_contact: "👤 कॉन्टैक्ट",
	preview_location: "📍 लोकेशन",
	preview_sticker: "🩵 स्टिकर",
	preview_gif: "जीआईएफ",
	preview_group_created: "ग्रुप बनाया गया",
	preview_member_added: "सदस्य जोड़ा गया",
	preview_member_removed: "सदस्य हटाया गया",
	preview_member_left: "सदस्य ने ग्रुप छोड़ा",
	preview_member_promoted: "नया एडमिन",
	preview_member_demoted: "एडमिन हटाया गया",
	preview_title_changed: "ग्रुप का नाम बदला",
	preview_avatar_changed: "ग्रुप की फ़ोटो बदली",
	preview_timer_changed: "गायब होने वाले मैसेज बदले गए",
	preview_member_joined: "सदस्य ग्रुप में शामिल हुआ",
	preview_description_changed: "ग्रुप का विवरण बदला",
	preview_permissions_changed: "ग्रुप सेटिंग्स बदलीं",
	preview_event_fallback: "बातचीत अपडेट हुई",

	// System messages in the TRANSCRIPT.
	system_event: "बातचीत अपडेट हुई",
	system_someone: "किसी ने",
	system_member_added: "{name} ने {target} को जोड़ा",
	system_member_removed: "{name} ने {target} को हटाया",
	system_member_left: "{name} ने छोड़ा",
	system_member_joined: "{name} आमंत्रण लिंक से शामिल हुए",
	system_member_promoted: "{name} ने {target} को एडमिन बनाया",
	system_member_demoted: "{name} ने {target} का एडमिन पद हटाया",
	system_now_admin: "{name} अब एडमिन हैं",
	system_no_longer_admin: "{name} अब एडमिन नहीं हैं",
	system_group_created: "{name} ने ग्रुप बनाया",
	system_group_created_named: '{name} ने "{title}" बनाया',
	system_title_changed: "{name} ने ग्रुप का नाम बदला",
	system_title_changed_named: '{name} ने नाम बदलकर "{title}" किया',
	system_avatar_changed: "{name} ने ग्रुप की फ़ोटो बदली",
	system_description_changed: "{name} ने ग्रुप का विवरण बदला",
	system_timer_off: "{name} ने गायब होने वाले मैसेज बंद किए",
	system_timer_on: "{name} ने गायब होने वाले मैसेज चालू किए",
	system_timer_on_for: "{name} ने मैसेज {duration} बाद गायब होने के लिए सेट किए",
	system_24_hours: "24 घंटे",
	system_days: "{n} दिन",
	system_hours: "{n} घंटे",
	system_permissions_changed: "{name} ने ग्रुप सेटिंग्स बदलीं",
	system_send_all: "{name} ने सभी सदस्यों को मैसेज भेजने की अनुमति दी",
	system_send_admins: "{name} ने केवल एडमिन को मैसेज भेजने की अनुमति दी",
	system_edit_all: "{name} ने सभी सदस्यों को ग्रुप जानकारी बदलने की अनुमति दी",
	system_edit_admins: "{name} ने केवल एडमिन को ग्रुप जानकारी बदलने की अनुमति दी",

	// Conversation
	today: "आज",
	yesterday: "कल",
	typing_indicator: "टाइप कर रहे हैं…",
	members_count: "{count} सदस्य",
	online: "ऑनलाइन",
	last_seen: "अंतिम बार {time} बजे देखा गया",
	back_to_chats: "चैट्स पर वापस जाएं",
	attachment_fallback: "अटैचमेंट",
	message_deleted: "यह मैसेज डिलीट कर दिया गया है",
	someone_fallback: "कोई",
	reply: "जवाब दें",
	react: "रिएक्ट करें",
	message_actions: "मैसेज के विकल्प",
	edit: "एडिट करें",
	delete: "डिलीट करें",
	retry: "फिर से कोशिश करें",
	remove: "हटाएं",
	edited: "एडिट किया गया",
	reaction_emoji_aria: "रिएक्शन इमोजी",
	clear: "साफ़ करें",
	poll_one_vote: "1 वोट",
	poll_votes: "{n} वोट",
	poll_closed: "बंद",
	poll_multi: "एक से अधिक चुनें",
	poll_new: "नया पोल",
	poll_question: "सवाल",
	poll_option: "विकल्प {n}",
	poll_allow_multiple: "एक से अधिक विकल्प चुनने दें",
	poll_create: "बनाएँ",
	sticker_new: "स्टिकर",
	sticker_empty: "अभी कोई स्टिकर पैक नहीं",
	sticker_label: "स्टिकर",
	sticker_label_named: "स्टिकर: {emoji}",
	gif_play: "एनिमेशन चलाएँ",
	cancel: "रद्द करें",
	not_sent: "भेजा नहीं गया",
	sending: "भेजा जा रहा है",

	// Contact and location cards.
	contact_card_unknown: "संपर्क",
	contact_open_chat: "चैट खोलें",

	// Pins — the first three are the Android client's own Hindi strings.
	action_pin: "पिन करें",
	action_unpin: "अनपिन करें",
	pin_bar_attachment: "पिन किया गया अटैचमेंट",
	pin_jump: "पिन किए गए मैसेज पर जाएं",
	pinned_marker: "पिन किया गया",

	// The disappearing timer.
	action_disappearing: "गायब होने वाले संदेश",
	disappear_off: "बंद",
	disappear_24h: "24 घंटे",
	disappear_7d: "7 दिन",
	disappear_90d: "90 दिन",
	disappear_note:
		"चुने गए समय के बाद इस चैट के नए संदेश सभी के लिए हटा दिए जाएँगे। हर बदलाव बातचीत में दर्ज होता है।",
	disappear_badge: "गायब होने वाले संदेश चालू हैं",
	disappear_message: "यह संदेश गायब हो जाएगा",
	more_options: "और विकल्प",

	// Composer
	replying_to: "जवाब",
	editing_label: "एडिट",
	cancel_x: "{label} रद्द करें",
	refusal_too_large: "भेजने के लिए बहुत बड़ी है (अधिकतम {cap} MB)।",
	refusal_unsupported: "वीडियो और वॉयस नोट फ़ोन से भेजें।",
	refusal_undecodable: "यह फ़ाइल तैयार नहीं की जा सकी।",
	edit_your_message: "अपना मैसेज एडिट करें",
	message_placeholder: "मैसेज",
	attach_a_file: "फ़ाइल अटैच करें",
	save: "सेव करें",
	send: "भेजें",
	composer_hint: "भेजने के लिए Enter · नई लाइन के लिए Shift+Enter",
	char_count: "{max} में से {length} अक्षर",
	// The format bar. The four style names are the ones Hindi readers meet in every other
	// editor they use — transliterated, not translated, because "मोटा" for bold reads as a
	// description of the letters rather than as the name of a control.
	format_bar: "फ़ॉर्मैटिंग",
	format_bold: "बोल्ड",
	format_italic: "इटैलिक",
	format_strike: "स्ट्राइकथ्रू",
	format_mono: "मोनोस्पेस",
	composer_admins_only: "केवल एडमिन संदेश भेज सकते हैं",

	// Media
	no_longer_stored: "अब उपलब्ध नहीं",
	sending_ellipsis: "भेजा जा रहा है…",
	downloading_ellipsis: "डाउनलोड हो रहा है…",
	download: "डाउनलोड करें",

	// Settings — the Android client's own Hindi where the phone has the string, so the two
	// settings trees read identically in both languages.
	settings: "सेटिंग्स",
	settings_profile: "प्रोफ़ाइल",
	settings_starred: "स्टार किए गए संदेश",
	settings_notifications: "नोटिफ़िकेशन",
	settings_privacy: "प्राइवेसी",
	settings_devices: "लिंक किए गए डिवाइस",
	settings_devices_count: "लिंक किए गए डिवाइस ({count})",
	settings_help: "मदद",
	settings_sign_out: "साइन आउट करें",
	settings_write_failed: "यह सेव नहीं हुआ। फिर कोशिश करें।",
	settings_back: "वापस",
	settings_saving: "सेव हो रहा है…",
	settings_confirm: "पुष्टि करें",

	deleted_account: "हटाया गया खाता",
	settings_delete_account: "खाता हटाएं",
	delete_account_confirm_title: "अपना खाता हटाएं?",
	delete_account_confirm_gone:
		"इसे वापस नहीं किया जा सकता। आप हर जगह से साइन आउट हो जाएंगे। आपका नाम, फ़ोटो, परिचय और ईमेल हटा दिए जाएंगे, साथ ही आपके सहेजे गए संदेश और आपका स्टेटस भी।",
	delete_account_confirm_stays:
		"आपने दूसरों को जो संदेश भेजे हैं, वे उनकी चैट में बने रहेंगे और हटाए गए खाते से आए दिखेंगे। आपका यूज़रनेम आरक्षित रहेगा, ताकि कोई और उसे न ले सके।",
	delete_account_confirm_export:
		"किसी चैट की कॉपी रखनी हो, तो पहले अपने फ़ोन पर चैट एक्सपोर्ट करें का इस्तेमाल करें।",
	delete_account_confirm_prompt:
		"पुष्टि करने के लिए अपना यूज़रनेम, {username}, टाइप करें।",
	delete_account_failed:
		"आपका खाता नहीं हटाया गया। अपना कनेक्शन जांचें और फिर कोशिश करें।",

	// Profile
	profile_display_name: "प्रदर्शित नाम",
	profile_about: "परिचय",
	profile_change_photo: "फ़ोटो बदलें",
	profile_remove_photo: "फ़ोटो हटाएं",

	// Privacy
	privacy_read_receipts: "पढ़ी गई रसीदें",
	privacy_read_receipts_note:
		"अगर यह बंद है, तो आपको भी दूसरों की पढ़ी गई रसीदें नहीं दिखेंगी। समूह चैट पर इसका असर नहीं होता।",
	privacy_last_seen: "अंतिम बार ऑनलाइन देखे जाने का समय",
	privacy_last_seen_note:
		"अगर आप 'कोई नहीं' चुनते हैं, तो जिनसे आप बात करते हैं वे यह नहीं देख पाएंगे कि आप अंतिम बार कब सक्रिय थे — और आप भी उनकी यह जानकारी नहीं देख पाएंगे।",
	privacy_everyone: "जिनसे आप बात करते हैं",
	privacy_nobody: "कोई नहीं",
	privacy_calls: "कॉल",
	privacy_force_relay: "कॉल में मेरा IP पता छिपाएँ",
	privacy_force_relay_note:
		"हर कॉल Skein के रिले से होकर जाएगी, इसलिए सामने वाले को आपका IP पता नहीं दिखेगा — कनेक्ट होने में थोड़ा ज़्यादा समय लगेगा।",
	privacy_two_step_pin: "दो-चरणीय पिन",
	privacy_blocked: "ब्लॉक किए गए संपर्क",
	privacy_blocked_count: "ब्लॉक किए गए संपर्क ({count})",
	privacy_on: "चालू",
	privacy_off: "बंद",

	// The PIN page
	pin_title: "नए डिवाइस पर पिन पूछें",
	pin_note:
		"छह अंकों का पिन, जो ईमेल किए गए कोड के बाद हर नए डिवाइस को दर्ज करना होगा। इसे वापस पाने का कोई तरीका नहीं है — भूल गए तो नए डिवाइस पर साइन इन नहीं कर पाएंगे।",
	pin_label: "छह अंकों का पिन",
	pin_confirm_label: "इसे फिर से दर्ज करें",
	pin_set: "पिन सेट करें",
	pin_change: "पिन बदलें",
	pin_turn_off: "पिन बंद करें",
	pin_invalid: "ठीक छह अंक दर्ज करें।",
	pin_mismatch: "ये दोनों पिन अलग हैं।",
	pin_turn_off_confirm: "पिन बंद करें? नए डिवाइस से यह पिन नहीं पूछा जाएगा।",

	// Blocked contacts
	blocked_empty: "आपने किसी को ब्लॉक नहीं किया है।",
	blocked_unblock: "अनब्लॉक करें",

	// Devices
	devices_this_browser: "यह ब्राउज़र",
	devices_revoke: "निष्क्रिय करें",
	devices_last_seen: "अंतिम बार {time} देखा गया",
	devices_last_seen_unknown: "अंतिम बार देखे जाने का समय अज्ञात",
	devices_revoke_confirm: "इस डिवाइस को निष्क्रिय करें? यह आपके संदेश नहीं पढ़ पाएगा।",
	devices_sign_out_confirm:
		"इस ब्राउज़र से साइन आउट करें? यहां रखी आपकी बातचीत की कॉपी हटा दी जाएगी।",
	settings_read_failed:
		"यह लोड नहीं हो सका। बंद करके फिर से खोलें और दोबारा कोशिश करें।",

	// Starred
	starred_title: "स्टार किए गए",
	starred_empty:
		"अभी तक कुछ भी स्टार नहीं किया गया। किसी संदेश पर स्टार चुनें ताकि वह यहाँ रहे।",
	starred_more: "और दिखाएं",
	starred_not_held: "पुराना संदेश — इसे लोड करने के लिए ऊपर स्क्रॉल करें",
	action_star: "स्टार करें",
	action_unstar: "स्टार हटाएं",
	starred_marker: "स्टार किया गया",

	// Notifications
	notify_enable: "इस ब्राउज़र में नोटिफ़िकेशन दिखाएं",
	notify_blocked: "आपके ब्राउज़र की सेटिंग में इस साइट के नोटिफ़िकेशन ब्लॉक हैं।",
	notify_unsupported: "यह ब्राउज़र नोटिफ़िकेशन नहीं दिखा सकता।",
	notify_pause_all: "इस ब्राउज़र में सभी नोटिफ़िकेशन रोकें",
	notify_paused: "नोटिफ़िकेशन रोके गए हैं",
	notify_paused_until: "{time} तक",
	notify_resume: "फिर शुरू करें",
	notify_still_arrive: "रुके रहने के दौरान भी संदेश आते रहेंगे और अपठित बने रहेंगे।",
	notify_pause_1h: "1 घंटा",
	notify_pause_8h: "8 घंटे",
	notify_pause_24h: "24 घंटे",

	// Help
	help_version: "वर्जन",
	help_report_problem: "समस्या बताएं",
	help_report_note:
		"बताएं कि क्या गड़बड़ हुई। रिपोर्ट में ऐप का वर्जन और इस डिवाइस की कुछ समय-जानकारी जाती है — आपके संदेश कभी नहीं।",
	help_report_placeholder: "क्या हुआ?",
	help_send_report: "रिपोर्ट भेजें",
	help_report_sent: "रिपोर्ट भेज दी गई। संपर्क करते समय {id} बताएं।",
	help_acknowledgements_title: "आभार",
	help_acknowledgements_licence_link: "लाइसेंस",
	help_acknowledgements_empty: "अभी आभार देने के लिए कुछ नहीं है।",

	// Chat info, the row menu and the folder strip
	chat_info: "चैट जानकारी",
	back_to_chat: "चैट पर वापस",
	chat_this_chat: "यह चैट",
	chat_muted: "म्यूट है",
	chat_pinned: "पिन है",
	chat_archived: "आर्काइव में है",
	muted: "म्यूट",
	action_mute: "म्यूट करें",
	action_unmute: "अनम्यूट करें",
	action_archive: "आर्काइव करें",
	action_unarchive: "अनआर्काइव करें",
	action_move_to_folder: "फ़ोल्डर में ले जाएं",
	action_mark_unread: "अपठित मार्क करें",
	action_mark_read: "पढ़ा हुआ मार्क करें",
	cd_marked_unread: "अपठित मार्क किया गया",
	mute_dialog_title: "नोटिफ़िकेशन कितनी देर के लिए म्यूट करें?",
	mute_8_hours: "8 घंटे",
	mute_1_week: "1 हफ़्ता",
	mute_always: "हमेशा",
	folders: "फ़ोल्डर",
	folder: "फ़ोल्डर",
	folder_all: "सभी",
	folder_none: "कोई नहीं",

	// Blocking from the chat
	block: "ब्लॉक करें",
	block_confirm_title: "{name} को ब्लॉक करें?",
	block_confirm_body:
		"अब आप और वे इस चैट में एक-दूसरे को संदेश नहीं भेज पाएंगे। आप दोनों जिन समूहों में साथ हैं, वे प्रभावित नहीं होंगे।",

	// The group's shared settings
	group_name: "समूह का नाम",
	group_description: "विवरण",
	group_description_placeholder: "समूह का विवरण जोड़ें",
	group_no_description: "कोई विवरण नहीं",
	group_members: "सदस्य",
	group_add_member: "किसी को जोड़ें",
	username_handle: "@यूज़रनेम",
	add: "जोड़ें",
	group_admin_tag: "एडमिन",
	group_promote: "एडमिन बनाएं",
	group_demote: "पद हटाएं",
	group_remove_confirm: "{name} को समूह से हटाएं?",
	group_permissions: "अनुमतियाँ",
	group_permission_send: "संदेश भेजना",
	group_permission_edit_info: "समूह की जानकारी बदलना",
	group_permission_all: "सभी सदस्य",
	group_permission_admins: "केवल एडमिन",
	group_leave: "समूह छोड़ें",
	group_leave_confirm:
		"यह समूह छोड़ें? यह आपके सभी डिवाइस से हट जाएगा, और वापस आने के लिए आपको नया आमंत्रण चाहिए होगा।",

	// The invite link
	invite_link: "इनवाइट लिंक",
	invite_link_note:
		"इस लिंक वाला कोई भी व्यक्ति समूह में शामिल हो सकता है। रीसेट करते ही पुराना लिंक काम करना बंद कर देता है।",
	invite_show: "आमंत्रण लिंक दिखाएँ",
	invite_none: "कोई आमंत्रण लिंक नहीं",
	invite_create: "लिंक बनाएँ",
	invite_reset: "लिंक रीसेट करें",
	invite_revoke: "लिंक रद्द करें",
	copy: "कॉपी करें",
	copied: "कॉपी हो गया",
	copy_failed: "कॉपी नहीं हो सका। लिंक चुनकर कॉपी करें।",

	// Joining by link
	menu_new: "नया",
	join_link_title: "लिंक से जुड़ें",
	join_link_label: "इनवाइट लिंक या कोड",
	join_link_invalid: "यह लिंक काम नहीं आया। इसे जांचें, या नया लिंक मांगें।",
	join_link_failed: "शामिल नहीं हो सके। अपना कनेक्शन जांचें और फिर कोशिश करें।",
	join_with_link: "लिंक से जुड़ें",
	join_group: "समूह में शामिल हों",

	// Composing a contact card and a location
	attach_contact: "संपर्क",
	attach_location: "स्थान",
	location_refused: "स्थान उपलब्ध नहीं — अनुमति जांचें और फिर कोशिश करें",
	contact_picker_title: "संपर्क साझा करें",
	contact_picker_empty: "अभी साझा करने के लिए कोई नहीं।",

	// Status
	story_mine: "मेरा स्टेटस",
	story_compose_title: "नया स्टेटस",
	story_text_hint: "स्टेटस लिखें",
	story_pick_photo: "फ़ोटो",
	story_post: "पोस्ट करें",
	story_photo_ready: "फ़ोटो चुनी गई — चाहें तो कैप्शन जोड़ें",
	story_caption_hint: "कैप्शन (वैकल्पिक)",
	story_viewers_title: "किसने देखा",
	story_viewers_count: "{count} बार देखा गया",
	story_viewers_loading: "लोड हो रहा है…",
	story_viewers_none: "अभी किसी ने नहीं देखा",
	story_post_failed: "पोस्ट नहीं हो सका — कनेक्शन जाँचें और दोबारा कोशिश करें",
	story_video_refused: "स्टेटस में अभी केवल फ़ोटो भेजी जा सकती है",
	story_previous: "पिछला स्टेटस",
	story_next: "अगला स्टेटस",
	story_pause: "रोकें",
	story_play: "चलाएं",
	story_close: "बंद करें",
	story_delete_confirm: "यह स्टेटस डिलीट करें?",
	story_palette_n: "रंग {n}",

	// Handles: the profile link, its QR, and the preview
	my_link_and_qr: "मेरा लिंक और QR",
	cd_my_qr: "आपके प्रोफ़ाइल लिंक का QR कोड",
	find_someone: "किसी को खोजें",
	user_preview_title: "प्रोफ़ाइल",
	user_preview_missing: "इस नाम से कोई नहीं मिला",
	user_preview_unreachable:
		"प्रोफ़ाइल लोड नहीं हो सकी। अपना कनेक्शन जांचें और फिर कोशिश करें।",
	user_preview_failed: "चैट नहीं खुल सकी। अपना कनेक्शन जांचें और फिर कोशिश करें।",
	message_action: "मैसेज करें",

	// Message requests and reporting
	requests: "अनुरोध",
	requests_empty: "कोई अनुरोध नहीं।",
	request_wants_to_message: "आपको संदेश भेजना चाहते हैं",
	request_accept: "स्वीकार करें",
	request_pending: "उन्होंने अभी आपका अनुरोध स्वीकार नहीं किया है",
	report: "रिपोर्ट करें",
	report_user: "{name} की रिपोर्ट करें",
	report_reason: "आप इसकी रिपोर्ट क्यों कर रहे हैं?",
	report_reason_spam: "स्पैम",
	report_reason_harassment: "उत्पीड़न",
	report_reason_other: "कुछ और",
	report_note_label: "टिप्पणी जोड़ें (वैकल्पिक)",
	report_send: "रिपोर्ट करें",
	report_sent: "रिपोर्ट कर दी गई। संपर्क करते समय {id} बताएं।",
	report_failed: "यह रिपोर्ट नहीं भेजी जा सकी। फिर कोशिश करें।",
	report_block_offer: "{name} को ब्लॉक भी करें?",
	report_not_now: "अभी नहीं",
	report_blocked: "{name} ब्लॉक कर दिए गए हैं।",
	report_done: "हो गया",

	// App shell
	choose_a_conversation: "एक बातचीत चुनें।",
};

export const dictionaries = { en, hi };

export type Locale = keyof typeof dictionaries;

function detectLocale(): Locale {
	const fromQuery =
		typeof location !== "undefined"
			? new URLSearchParams(location.search).get("lang")
			: null;
	const fromNavigator =
		typeof navigator !== "undefined" ? navigator.language : "";
	const requested = fromQuery ?? fromNavigator;
	const prefix = requested.slice(0, 2).toLowerCase();
	return prefix in dictionaries ? (prefix as Locale) : "en";
}

export const locale: Locale = detectLocale();

if (typeof document !== "undefined") {
	document.documentElement.lang = locale;
}

/**
 * The privacy policy in the language this client is shown in. The page is one document in
 * English and Hindi, and `?lang=hi` selects the Hindi text; every link to it uses this, so a
 * Hindi reader never lands on the English one.
 */
export const privacyHref = `/privacy?lang=${locale}`;

/**
 * `{name}`-style interpolation over the active locale's template, falling back to the
 * placeholder itself if a var is missing — a missing var is a bug worth seeing, not a blank.
 */
export function t(key: Key, vars?: Record<string, string | number>): string {
	const template = dictionaries[locale][key];
	if (!vars) return template;
	return template.replace(/\{(\w+)\}/g, (match, name: string) => {
		const value = vars[name];
		return value === undefined ? match : String(value);
	});
}
