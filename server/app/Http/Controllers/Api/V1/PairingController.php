<?php

declare(strict_types=1);

namespace App\Http\Controllers\Api\V1;

use App\Actions\Pairing\CollectPairing;
use App\Actions\Pairing\ConfirmPairing;
use App\Actions\Pairing\OpenPairingSession;
use App\Exceptions\ApiException;
use App\Http\Controllers\Controller;
use App\Http\Requests\Pairing\ConfirmPairingRequest;
use App\Http\Requests\Pairing\OpenPairingRequest;
use App\Models\User;
use App\Support\Present;
use Illuminate\Http\JsonResponse;
use Illuminate\Http\Request;
use Illuminate\Http\Response;

/**
 * Device pairing: how a browser becomes a first-class device without ever seeing the account's
 * email or its login code.
 */
class PairingController extends Controller
{
    /**
     * POST /link -- opens a pairing session.
     *
     * CREATES NO device AND ISSUES NO CREDENTIAL, and reads no account state of any kind: there
     * is no address in the request and no `users` query behind it, so the response is identical
     * whatever accounts do or do not exist.
     *
     * `secret` appears in this response and in no other, ever. It is the one value in the
     * exchange that must never be displayed, never encoded into the QR, and never written
     * anywhere the browser's own memory.
     */
    public function open(OpenPairingRequest $request, OpenPairingSession $open): JsonResponse
    {
        $session = $open->handle($request->deviceName());

        return response()->json([
            'code' => $session['code'],
            'secret' => $session['secret'],
            'expires_at' => $session['expires_at']->toIso8601ZuluString('millisecond'),
        ]);
    }

    /** GET /link -- collects the credential, authorised BY the SECRET. */
    public function collect(Request $request, CollectPairing $collect): JsonResponse
    {
        $secret = (string) $request->header('X-Pairing-Secret');

        // An absent secret is not a separate failure. It names no session, and neither does a
        // wrong one.
        $result = $secret === '' ? null : $collect->handle($secret);

        if ($result === null) {
            throw ApiException::notFound();
        }

        if ($result['status'] === 'pending') {
            return response()->json(['status' => 'pending']);
        }

        $device = $result['device'];
        $user = $device->user;

        /*
         * The verification path's success payload, minus its `needs_profile` arm: a pairing is
         * confirmed by a device inside the profile-complete group, so the owning account
         * always has one. The paired client needs both identifiers to subscribe --
         * `private-user.{id}` and `private-device.{id}`, exactly twice, as the Android client
         * does.
         *
         * Nothing here names the account's email address and nothing here is any other
         * device's credential.
         */
        return response()->json([
            'status' => 'linked',
            'token' => $result['token'],
            'device' => Present::device($device, current: true),
            'user' => Present::user($user),
        ]);
    }

    /**
     * POST /devices/link -- confirms a pairing, authorised by the phone'S own BEARER token and
     * taking A CODE.
     *
     * There is no path through this method that accepts a pairing secret.
     *
     * The owner of the created device is the user the presented credential resolved to. No
     * owner is read from the request body, because ownership taken from a request body is the
     * shape that turns a confirmation into a grant -- and `ConfirmPairingRequest` has no field
     * that could carry one.
     */
    public function confirm(ConfirmPairingRequest $request, ConfirmPairing $confirm): Response
    {
        /** @var User $user */
        $user = $request->user();

        $confirm->handle($user, $request->code());

        return response()->noContent();
    }
}
