<!DOCTYPE html>
<html lang="{{ $lang }}">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>{{ $lang === 'hi' ? 'प्राइवेसी' : 'Privacy' }} — Skein</title>
    <style>
        :root { color-scheme: light dark; }
        body {
            margin: 0 auto; padding: 2rem 1.25rem; max-width: 46rem;
            font: 16px/1.65 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
            background: #faf7f2; color: #23262e;
        }
        @media (prefers-color-scheme: dark) { body { background: #14161d; color: #e9e6e0; } }
        h1 { font-size: 1.6rem; margin-bottom: .25rem; }
        h2 { font-size: 1.1rem; margin-top: 2rem; }
        .meta { color: #77716a; font-size: .9rem; margin-top: 0; }
        @media (prefers-color-scheme: dark) { .meta { color: #8b8e99; } }
        .meta a { color: inherit; }
        .draft {
            border-left: 3px solid #c65b3f; padding: .75rem 1rem; margin: 1.5rem 0;
            background: rgba(198, 91, 63, .08);
        }
    </style>
</head>
<body>
    @include('privacy.'.$lang)
</body>
</html>
