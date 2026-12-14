// Kotlin's reporter writes each TeamCity event without a newline. A large suite
// can exceed the Gradle parser's line limit and lose otherwise successful results.
{
    const reporterKey = 'reporter:karma-kotlin-reporter';
    const pluginIndex = config.plugins.findIndex((plugin) => plugin?.[reporterKey]);
    const plugin = config.plugins[pluginIndex];
    const [provider, KotlinReporter] = plugin[reporterKey];

    function KotlinReporterWithLines(baseReporterDecorator, config, emitter) {
        KotlinReporter.call(this, (reporter) => {
            baseReporterDecorator(reporter);
            const write = reporter.write;
            reporter.write = function (message, ...args) {
                const line = message.startsWith('##teamcity[') ? `${message}\n` : message;
                write.call(this, line, ...args);
            };
        }, config, emitter);

        // Karma calls process.exit after its exit listeners finish. When Gradle
        // reads more slowly than Node writes, the tail of the report is still
        // buffered. Queue a callback behind those writes before allowing exit.
        emitter.on('exit', (done) => {
            process.stdout.write('', (error) => done(error ? 1 : 0));
        });
    }

    KotlinReporterWithLines.$inject = KotlinReporter.$inject;
    config.plugins[pluginIndex] = { ...plugin, [reporterKey]: [provider, KotlinReporterWithLines] };
}
