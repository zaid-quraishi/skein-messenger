<?php

declare(strict_types=1);

return [
    'default' => env('FIREBASE_PROJECT', 'app'),

    'projects' => [
        'app' => [

            /*
             * Credentials / Service Account
             *
             * In order to access a Firebase project and its related services using a server
             * SDK, requests must be authenticated. For server-to-server communication this is
             * done with a Service Account.
             *
             * If you don't already have generated a Service Account, you can do so by following
             * the instructions from the official documentation pages at
             */

            /*
             * Skein: the service account is a MOUNTED FILE, never an inline env var -- env vars
             * leak into phpinfo(), crash dumps and ps output, and this credential can push to
             * every device. A relative value is resolved against the application root so the
             * path does not depend on the process working directory (php-fpm chdir's to
             * public/).
             *
             * The file is absent in local development and the app boots cleanly without it:
             * kreait only reads it when a Firebase component is first resolved, which nothing
             * does until the push job runs.
             */
            'credentials' => (function (): ?string {
                $path = env('FIREBASE_CREDENTIALS', env('GOOGLE_APPLICATION_CREDENTIALS'));

                if (! is_string($path) || $path === '') {
                    return null;
                }

                return preg_match('#^(/|[A-Za-z]:[\\\\/])#', $path) === 1
                    ? $path
                    : base_path($path);
            })(),

            'auth' => [
                'tenant_id' => env('FIREBASE_AUTH_TENANT_ID'),
            ],

            'firestore' => [

                /*
                 * If you want to access a Firestore database other than the default database,
                 * enter its name here.
                 *
                 * By default, the Firestore client will connect to the `(default)` database.
                 */

            ],

            'database' => [

                /*
                 * In most of the cases the project ID defined in the credentials file
                 * determines the URL of your project's Realtime Database. If the connection to
                 * the Realtime Database fails, you can override its URL with the value you see
                 * at
                 *
                 * https://console.firebase.google.com/u/1/project/_/database
                 *
                 * Please make sure that you use a full URL like, for example,
                 * https://my-project-id.firebaseio.com
                 */

                'url' => env('FIREBASE_DATABASE_URL'),

                /*
                 * As a best practice, a service should have access to only the resources it
                 * needs. To get more fine-grained control over the resources a Firebase app
                 * instance can access, use a unique identifier in your Security Rules to
                 * represent your service.
                 */

            ],

            'storage' => [

                /*
                 * Your project's default storage bucket usually uses the project ID as its
                 * name. If you have multiple storage buckets and want to use another one as
                 * the default for your application, you can override it here.
                 */

                'default_bucket' => env('FIREBASE_STORAGE_DEFAULT_BUCKET'),

            ],

            'cache_store' => env('FIREBASE_CACHE_STORE', 'file'),

            /*
             * Logging
             *
             * Enable logging of HTTP interaction for insights and/or debugging.
             *
             * Log channels are defined in config/logging.php
             *
             * Successful HTTP messages are logged with the log level 'info'. Failed HTTP
             * messages are logged with the log level 'notice'.
             */

            'logging' => [
                'http_log_channel' => env('FIREBASE_HTTP_LOG_CHANNEL'),
                'http_debug_log_channel' => env('FIREBASE_HTTP_DEBUG_LOG_CHANNEL'),
            ],

            /*
             * HTTP Client Options
             *
             * Behavior of the HTTP Client performing the API requests
             */

            'http_client_options' => [

                /* Use a proxy that all API requests should be passed through. (default: none) */

                'proxy' => env('FIREBASE_HTTP_CLIENT_PROXY'),

                /*
                 * Set the maximum amount of seconds (float) that can pass before a request is
                 * considered timed out
                 */

                'timeout' => env('FIREBASE_HTTP_CLIENT_TIMEOUT'),

                'guzzle_middlewares' => [
                ],
            ],
        ],
    ],
];
