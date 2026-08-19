package io.quarkus.subway.cli;

import picocli.CommandLine;
import picocli.CommandLine.Command;

@Command(name = "subway", mixinStandardHelpOptions = true,
        version = "subway 1.0.0-SNAPSHOT",
        description = "Subway Maven artifact publishing CLI",
        subcommands = {SetupCommand.class, LoginCommand.class, GpgCommand.class, NamespaceCommand.class})
public class SubwayCli implements Runnable {

    public static void main(String[] args) {
        System.exit(new CommandLine(new SubwayCli()).execute(args));
    }

    @Override
    public void run() {
        new CommandLine(this).usage(System.out);
    }
}
