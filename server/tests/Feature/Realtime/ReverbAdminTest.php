<?php

declare(strict_types=1);

use App\Support\ReverbAdmin;
use Illuminate\Http\Client\ConnectionException;
use Illuminate\Support\Facades\Http;
use Illuminate\Support\Facades\Log;
use Psr\Log\LoggerInterface;

it('logs a warning when Reverb answers terminate_connections with a non-2xx status', function () {
    Http::fake(['*/terminate_connections*' => Http::response(['error' => 'nope'], 422)]);

    $logger = Mockery::mock(LoggerInterface::class);
    $logger->shouldReceive('warning')
        ->once()
        ->with('reverb.terminate.failed', Mockery::on(
            fn (array $context) => $context['device_id'] === 77 && $context['reason'] === 'http_422',
        ));
    Log::shouldReceive('channel')->with('skein')->andReturn($logger);

    $result = ReverbAdmin::terminateConnections(userId: 1, deviceId: 77);

    expect($result)->toBeFalse();
});

it('still returns false and logs on a genuine transport failure, unchanged', function () {
    Http::fake(['*/terminate_connections*' => fn () => throw new ConnectionException('refused')]);

    $logger = Mockery::mock(LoggerInterface::class);
    $logger->shouldReceive('warning')
        ->once()
        ->with('reverb.terminate.failed', Mockery::on(
            fn (array $context) => $context['device_id'] === 77 && str_contains($context['reason'], 'refused'),
        ));
    Log::shouldReceive('channel')->with('skein')->andReturn($logger);

    expect(ReverbAdmin::terminateConnections(userId: 1, deviceId: 77))->toBeFalse();
});

it('logs nothing and returns true on a 2xx', function () {
    Http::fake(['*/terminate_connections*' => Http::response(['ok' => true], 200)]);

    $logger = Mockery::mock(LoggerInterface::class);
    $logger->shouldNotReceive('warning');
    Log::shouldReceive('channel')->with('skein')->andReturn($logger);

    expect(ReverbAdmin::terminateConnections(userId: 1, deviceId: 77))->toBeTrue();
});
