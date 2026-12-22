<?php

use App\Jobs\PruneAuthArtifacts;
use Illuminate\Foundation\Inspiring;
use Illuminate\Support\Facades\Artisan;
use Illuminate\Support\Facades\Schedule;

Artisan::command('inspire', function () {
    $this->comment(Inspiring::quote());
})->purpose('Display an inspiring quote');

/*
 * Provisional accounts, spent codes and aged audit rows. Daily is frequent enough: the
 * thirty-day and one-hundred-and-eighty-day windows have no boundary anyone can observe.
 */
Schedule::job(new PruneAuthArtifacts)->dailyAt('03:20')->onOneServer();

Schedule::command('skein:check-invariants')
    ->everyFifteenMinutes()
    ->onOneServer()
    ->withoutOverlapping();

Schedule::command('skein:reverb-ping')
    ->everyFifteenMinutes()
    ->onOneServer()
    ->withoutOverlapping();

Schedule::command('skein:digest')->dailyAt('06:00')->onOneServer();

Schedule::command('skein:evict-media')
    ->hourly()
    ->onOneServer()
    ->withoutOverlapping();

Schedule::command('skein:sweep-media')
    ->dailyAt('03:40')
    ->onOneServer()
    ->withoutOverlapping();

Schedule::command('skein:promote-scheduled')
    ->everyMinute()
    ->onOneServer()
    ->withoutOverlapping();

Schedule::command('skein:sweep-expired')
    ->everyMinute()
    ->onOneServer()
    ->withoutOverlapping();

Schedule::command('skein:sweep-saved-messages')
    ->everyMinute()
    ->onOneServer()
    ->withoutOverlapping();

Schedule::command('skein:sweep-stories')
    ->everyMinute()
    ->onOneServer()
    ->withoutOverlapping();

Schedule::command('skein:prune-pairings')
    ->everyFiveMinutes()
    ->onOneServer()
    ->withoutOverlapping();
