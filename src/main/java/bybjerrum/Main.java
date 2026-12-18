package bybjerrum;

import bybjerrum.config.ApplicationConfig;
import bybjerrum.config.HibernateConfig;

public class Main {

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("--check-baseline")) {
            System.out.println("Existing BornQuiz schema matches V" + HibernateConfig.checkDatabaseBaseline() + ".");
            return;
        }
        if (args.length == 1 && args[0].startsWith("--baseline=")) {
            HibernateConfig.baselineExistingDatabase(Integer.parseInt(args[0].substring("--baseline=".length())));
            return;
        }
        if (args.length != 0) {
            throw new IllegalArgumentException("Usage: java -jar app.jar [--check-baseline | --baseline=5|6|7]");
        }
        ApplicationConfig appConfig = new ApplicationConfig();
        appConfig.runApplication();

    }
}
