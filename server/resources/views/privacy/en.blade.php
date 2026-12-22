{{-- The English text of the privacy policy. `privacy.blade.php` has the rules; `hi` is the same document. --}}
    <h1>Privacy</h1>
    <p class="meta">Version {{ $version }} · <a href="?lang=hi" hreflang="hi" lang="hi">हिन्दी में पढ़ें</a></p>

    <p class="draft">
        <strong>This document is a draft and has not been reviewed by a lawyer.</strong>
        What it says about how Skein behaves is accurate. It is not yet a complete
        privacy policy and must not be relied on as one.
    </p>

    <h2>Your messages are stored so the server can read them</h2>
    <p>
        Message content is stored in a form our server can read. That is a deliberate
        design decision, not an oversight. It is what makes search work across
        everything you have ever sent, and what lets a new device pull your whole
        history without you moving keys between phones. Skein does not claim to be an
        encrypted messenger and does not position itself as one.
    </p>

    <h2>Calls are encrypted between devices and are never recorded</h2>
    <p>
        Call audio and video are encrypted directly between the two devices on the
        call and are never recorded or stored. The signalling that sets a call up —
        including each device's identifying fingerprint — is relayed through our
        server, the same as everything else on this page.
    </p>

    <h2>The push itself carries no message text</h2>
    <p>
        The push notification that wakes your device is empty: it only says a
        conversation changed, and it passes through Google's infrastructure to get
        there. Your device then fetches the message from our server and builds the
        notification you actually see from it — including its text, and including
        on a locked screen.
    </p>

    <h2>What we store</h2>
    <p>
        Your email address, username and display name; your messages and their
        attachments; and the devices signed in to your account, including each
        device's push notification token.
    </p>
    <p>
        We also keep: a sign-in history (email address, IP address and user agent,
        kept for 180 days), your calls (who, when and how long — never the audio or
        video), your unsent drafts, the stories you post and who has viewed them,
        your avatar image, and your presence (whether you are online, and when you
        were last seen).
    </p>

    <h2>Deleting your account</h2>
    <p>
        You can delete your account from within the app. It is immediate and
        cannot be undone, and support cannot reverse it. Your name, photo, About
        text and email are removed, every device is signed out, and your saved
        (starred) messages and stories go with them.
    </p>
    <p>
        It does not reach into other people's history. Messages you have already
        sent stay in the conversations you sent them to, shown as from a deleted
        account, along with any reactions, votes, pins and mentions on them. Calls
        and reports you were part of are unaffected, and your username stays
        reserved so nobody else can take it. To keep a copy of a chat, use Export
        chat on your phone first.
    </p>

    <h2>How you agree to this policy, and how it changes</h2>
    <p>
        You agree to this policy when you continue past the sign-in screen, which
        links to it. We record which version you agreed to, when, and
        on which of your devices. If we change it, the app shows a short notice
        that links to the new version. Continuing to use Skein after that notice
        means you agree to the new version, and we record that too.
    </p>
