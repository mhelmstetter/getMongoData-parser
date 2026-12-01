package com.mongodb.getmongodata;

import java.io.File;

import org.apache.commons.cli.CommandLine;
import com.mongodb.wellnesschecker.MwcMultiSectionParser;
import org.apache.commons.cli.CommandLineParser;
import org.apache.commons.cli.GnuParser;
import org.apache.commons.cli.HelpFormatter;
import org.apache.commons.cli.Option;
import org.apache.commons.cli.OptionBuilder;
import org.apache.commons.cli.Options;

public class GetMongoDataParserApp {
    
    private static Options options;

    @SuppressWarnings("static-access")
    private static CommandLine initializeAndParseCommandLineOptions(String[] args) {
        options = new Options();
        options.addOption(new Option("help", "print this message"));
        options.addOption(OptionBuilder.withArgName("getMongoData log file").hasArgs().withLongOpt("file")
                .isRequired(true).create("f"));
        options.addOption(OptionBuilder.withArgName("output file").hasArg().withLongOpt("output")
                .isRequired(false).create("o"));
        options.addOption(OptionBuilder.withArgName("connection uri (to store output)").hasArg().withLongOpt("uri")
                .isRequired(false).create("c"));
        options.addOption(OptionBuilder.withArgName("stats field prefix").hasArg().withLongOpt("prefix")
                .isRequired(false).create("p"));
        options.addOption(OptionBuilder.withArgName("namespace exclusion filter").hasArgs().withLongOpt("exclude")
                .isRequired(false).create("x"));
        options.addOption(OptionBuilder.withArgName("skip writing sample documents").withLongOpt("nosample")
                .isRequired(false).create("n"));
        options.addOption(OptionBuilder.withArgName("generate shard stats report").withLongOpt("shardStats")
                .isRequired(false).create("s"));

        CommandLineParser parser = new GnuParser();
        CommandLine line = null;
        try {
            line = parser.parse(options, args);
            if (line.hasOption("help")) {
                printHelpAndExit(options);
            }
        } catch (org.apache.commons.cli.ParseException e) {
            System.out.println(e.getMessage());
            printHelpAndExit(options);
        } catch (Exception e) {
            e.printStackTrace();
            printHelpAndExit(options);
        }

        return line;
    }

    private static void printHelpAndExit(Options options) {
        HelpFormatter formatter = new HelpFormatter();
        formatter.printHelp("logParser", options);
        System.exit(-1);
    }

    private static String detectJsonFormat(File jsonFile) {
        try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.FileReader(jsonFile))) {
            StringBuilder content = new StringBuilder();
            String line;
            int lineCount = 0;
            // Read first few lines to detect format
            while ((line = reader.readLine()) != null && lineCount < 10) {
                content.append(line);
                lineCount++;
            }
            String firstLines = content.toString();

            // Check for v2 format markers (databaseStats at top level)
            if (firstLines.contains("\"databaseStats\"") &&
                firstLines.contains("\"serverInfo\"")) {
                return "v2";
            }

            // Otherwise assume v1 format
            return "v1";
        } catch (Exception e) {
            System.err.println("Error detecting JSON format: " + e.getMessage());
            return "v1"; // Default to v1
        }
    }

    public static void main(String[] args) throws Exception {
        CommandLine line = initializeAndParseCommandLineOptions(args);
        //String filename = (String)line.getOptionValue("f");
        String[] fileNames = line.getOptionValues("f");
        System.out.println("fileNames: " + fileNames);
        File[] files = new File[fileNames.length];
        int i = 0;
        for (String fn : fileNames) {
            files[i++] = new File(fn);
        }
        String output = line.getOptionValue("o");
        String connectionUri = line.getOptionValue("c");
        String prefix = line.getOptionValue("p");
        String[] filters = line.getOptionValues("x");
        boolean skipSamples = line.hasOption("n");
        boolean shardStats = line.hasOption("s");
        if (MwcMultiSectionParser.isMultiSectionFormat(files[0])) {
            MwcMultiSectionParser parser = new MwcMultiSectionParser();
            for (File f : files) {
                parser.parse(f);
            }
        } else if (fileNames.length > 0 && fileNames[0].endsWith(".json")) {
        	// Detect JSON format by checking first few lines
        	String jsonFormat = detectJsonFormat(files[0]);

        	if ("v2".equals(jsonFormat)) {
        		GetMongoDataParserJsonV2 parser = new GetMongoDataParserJsonV2(files[0]);
        		parser.parse();
        	} else {
        		GetMongoDataParserJson parser = new GetMongoDataParserJson(files[0]);
        		parser.parse();
        	}

        } else {
        	GetMongoDataParser parser = new GetMongoDataParser(files, output, connectionUri, filters, skipSamples, prefix, shardStats);
            parser.parse();
        }
        
    }

}
