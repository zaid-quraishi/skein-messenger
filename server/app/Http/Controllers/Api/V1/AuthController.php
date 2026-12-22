<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Auth\CompleteProfile;
use App\Actions\Auth\IssueAuthCode;
use App\Actions\Auth\VerifyAuthCode;
use App\Actions\Devices\RegisterDevice;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Http\Requests\Auth\CompleteProfileRequest;
use App\Http\Requests\Auth\StartAuthRequest;
use App\Http\Requests\Auth\VerifyAuthRequest;
use App\Jobs\SendAuthCodeEmail;
use App\Models\User;
use App\Support\AuthAudit;
use App\Support\Present;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Response;

class AuthController extends Controller
{
    /**
     * POST /auth/start -- always 202, always empty, always the same headers.
     *
     * The constant-time property is earned structurally, not by padding: this method never
     * reads the `users` table, so no branch here has a duration that depends on whether an
     * account exists. The lockout branch differs only by skipping a Redis LPUSH.
     */
    public function start(StartAuthRequest $request, IssueAuthCode $issue): Response
    {
        $email = $request->normalisedEmail();

        $issued = $issue->handle($email);

        if ($issued !== null) {
            SendAuthCodeEmail::dispatch($email, $issued['code'], $issued['expires_at']);
        }

        AuthAudit::record($email, $request->ip(), AuthAudit::CODE_REQUESTED, $request->userAgent());

        return response()->noContent(202);
    }

    /** POST /auth/verify -- consumes the code and mints exactly one credential. */
    public function verify(
        VerifyAuthRequest $request,
        VerifyAuthCode $verify,
        RegisterDevice $register,
    ): JsonResponse {
        $email = $request->normalisedEmail();

        try {
            $verify->handle(
                $email,
                (string) $request->validated('code'),
                $request->validated('pin'),
            );
        } catch (ApiException $exception) {
            AuthAudit::record(
                $email,
                $request->ip(),
                $verify->lockoutArmed ? AuthAudit::LOCKED_OUT : AuthAudit::VERIFY_FAILED,
                $request->userAgent(),
            );

            throw $exception;
        }

        ['user' => $user, 'device' => $device, 'token' => $token] =
            $register->handle($email, $request->device());

        if ($request->boolean('policy_accepted')) {
            $user->recordConsent((int) config('skein.consent_version'), 'sign_in', (int) $device->id);
        }

        AuthAudit::record($email, $request->ip(), AuthAudit::VERIFY_OK, $request->userAgent());

        $payload = [
            'token' => $token,
            'device' => Present::device($device, current: true),
        ];

        /* No `consent_owed` here any more, nor on `POST /auth/profile`, nor on the delta. */
        if ($user->hasCompleteProfile()) {
            $payload['user'] = Present::user($user);
        } else {
            $payload['needs_profile'] = true;
        }

        return response()->json($payload);
    }

    /** POST /auth/profile -- callable exactly once per account. */
    public function profile(CompleteProfileRequest $request, CompleteProfile $complete): JsonResponse
    {
        /** @var User $user */
        $user = $request->user();

        $updated = $complete->handle(
            $user,
            (string) $request->validated('username'),
            (string) $request->validated('display_name'),
        );

        AuthAudit::record(
            $updated->email,
            $request->ip(),
            AuthAudit::PROFILE_COMPLETED,
            $request->userAgent(),
        );

        // No `consent_owed`: see `verify`.
        return response()->json(['user' => Present::user($updated)]);
    }
}
