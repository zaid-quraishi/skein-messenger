<?php

declare(strict_types=1);

namespace App\Exceptions;

use RuntimeException;

/**
 * The guarded write matched nothing AND the requester was entitled to perform the operation, so
 * the operation was a no-op: adding someone already present, removing someone already gone,
 * promoting an existing admin, setting the title to the value it already holds.
 *
 * It is thrown to ROLL the TRANSACTION back and nothing else.
 */
final class MembershipUnchanged extends RuntimeException {}
