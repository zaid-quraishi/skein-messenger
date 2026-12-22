<?php

declare(strict_types=1);

namespace Database\Seeders;

use App\Actions\Auth\CompleteProfile;
use App\Actions\Conversations\AcceptConversation;
use App\Actions\Conversations\CreateGroup;
use App\Actions\Conversations\FindOrCreateDirectConversation;
use App\Actions\Devices\RegisterDevice;
use App\Actions\Messaging\SendMessage;
use App\Data\SendMessageData;
use App\Models\User;
use Illuminate\Database\Seeder;
use Illuminate\Support\Str;
use RuntimeException;

/**
 * Three invented people with a short history, for a local run.
 *
 * Everything goes through the product's own actions, never a factory: an account the
 * application could not have created is a source of behaviour it never has. There is no
 * password to seed, because the product has none -- sign-in is a code sent by email.
 */
class DatabaseSeeder extends Seeder
{
    public function __construct(
        private readonly RegisterDevice $register,
        private readonly CompleteProfile $complete,
        private readonly FindOrCreateDirectConversation $direct,
        private readonly AcceptConversation $accept,
        private readonly CreateGroup $group,
        private readonly SendMessage $send,
    ) {}

    public function run(): void
    {
        if (app()->environment('production')) {
            throw new RuntimeException('The demo seeder refuses to run with APP_ENV=production.');
        }

        if (User::query()->where('email', 'asha@example.com')->exists()) {
            return;
        }

        $asha = $this->person('asha@example.com', 'asha', 'Asha Demo');
        $ravi = $this->person('ravi@example.com', 'ravi', 'Ravi Demo');
        $mina = $this->person('mina@example.com', 'mina', 'Mina Demo');

        $chat = (int) $this->direct->handle($asha, $ravi)->id;
        $this->say($chat, $asha, 'Hi Ravi, are we still on for Saturday?');
        $this->accept->handle($chat, $ravi);
        $this->say($chat, $ravi, 'Yes! I will bring the *good* coffee.');
        $this->say($chat, $asha, 'Then I will bring the maps.');

        $walk = (int) $this->group->handle($asha, 'Weekend walk', null, ['ravi', 'mina'], (string) Str::uuid())['id'];
        $this->say($walk, $asha, 'Made us a group so nobody misses the plan.');
        $this->say($walk, $mina, 'Which way are we going?');
        $this->say($walk, $asha, 'Which route?', ['options' => ['Along the river', 'Over the hill'], 'multi' => false]);
    }

    private function person(string $email, string $username, string $name): int
    {
        $user = $this->register->handle($email, ['name' => 'Seeded phone', 'platform' => 'android'])['user'];

        return (int) $this->complete->handle($user, $username, $name)->id;
    }

    /** @param  array<string, mixed>|null  $poll */
    private function say(int $conversation, int $sender, string $body, ?array $poll = null): void
    {
        $this->send->handle(new SendMessageData(
            conversationId: $conversation,
            senderId: $sender,
            senderDeviceId: null,
            clientId: (string) Str::uuid(),
            type: $poll === null ? 'text' : 'poll',
            body: $body,
            poll: $poll,
        ));
    }
}
