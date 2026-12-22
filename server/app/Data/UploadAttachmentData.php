<?php

declare(strict_types=1);

namespace App\Data;

use Illuminate\Http\UploadedFile;

/**
 * Everything the upload needs, with the client-controllable and server-derived halves visibly
 * separated -- the split `SendMessageData` makes for a send.
 */
final readonly class UploadAttachmentData
{
    public function __construct(
        public int $uploaderId,
        public mixed $meta,
        public ?UploadedFile $file,
        public ?UploadedFile $thumb,
    ) {}
}
