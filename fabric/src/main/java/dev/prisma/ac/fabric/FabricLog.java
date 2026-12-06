package dev.prisma.ac.fabric;

import org.slf4j.LoggerFactory;

import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/** The core logs through java.util.logging; on Fabric the records go to the server's log (SLF4J). */
final class FabricLog {

    private FabricLog() {
    }

    static Logger create() {
        org.slf4j.Logger out = LoggerFactory.getLogger("PrismaAC");
        Logger logger = Logger.getLogger("PrismaAC");
        logger.setUseParentHandlers(false);
        for (Handler h : logger.getHandlers()) {
            logger.removeHandler(h);
        }
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                String text = record.getMessage();
                Throwable error = record.getThrown();
                int level = record.getLevel().intValue();
                if (level >= Level.SEVERE.intValue()) {
                    out.error(text, error);
                } else if (level >= Level.WARNING.intValue()) {
                    out.warn(text, error);
                } else if (level >= Level.INFO.intValue()) {
                    out.info(text, error);
                } else {
                    out.debug(text, error);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        logger.setLevel(Level.INFO);
        return logger;
    }
}
