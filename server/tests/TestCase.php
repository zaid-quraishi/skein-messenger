<?php

namespace Tests;

use Illuminate\Foundation\Testing\TestCase as BaseTestCase;
use Illuminate\Testing\TestResponse;

abstract class TestCase extends BaseTestCase
{
    /**
     * Laravel keeps one application instance for the whole test, and `RequestGuard` memoises
     * the user it resolved on the first authenticated request. In production every request is
     * a fresh process, so a test that makes two requests with two different bearer tokens
     * would otherwise see the first token's user for both -- and quietly prove nothing.
     *
     * Forgetting the guards before each dispatch restores the production property: one
     * request, one credential resolution.
     */
    public function call($method, $uri, $parameters = [], $cookies = [], $files = [], $server = [], $content = null): TestResponse
    {
        $this->app?->make('auth')->forgetGuards();

        return parent::call($method, $uri, $parameters, $cookies, $files, $server, $content);
    }
}
