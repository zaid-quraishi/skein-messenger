<?php

declare(strict_types=1);

namespace App\Data;

/**
 * `since_rev` is EXCLUSIVE: the client holds everything at or below it, and asks for what came
 * after. That is what makes an empty batch mean exactly "you are current" and lets a replayed
 * batch be applied idempotently.
 */
final readonly class SyncRequestData
{
    /** @param  array<int, int>  $cursors  conversation id => exclusive since_rev */
    public function __construct(
        public array $cursors,
        public int $limit,
    ) {}
}
