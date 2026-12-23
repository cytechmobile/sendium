package gr.cytech.sendium.core.smpp.server.tasks;

import gr.cytech.sendium.core.smpp.server.SmppServerWorker;
import gr.cytech.sendium.util.ApplicationLog;

import static gr.cytech.sendium.util.ApplicationLog.field;

public class PrintStatisticsTask implements Runnable {
    private final SmppServerWorker worker;

    public PrintStatisticsTask(SmppServerWorker worker) {
        this.worker = worker;
    }

    public void run() {
        ApplicationLog.write(worker.statsLogger.atInfo(), "printSmppServerStatistics", ApplicationLog.Status.SUCCESS,
                field("phase", "start"));
        worker.printServerTotalStatistics();
        worker.printSessionsTotalStatistics();
        worker.printServerConnectionsStatistics();
        ApplicationLog.write(worker.statsLogger.atInfo(), "printSmppServerStatistics", ApplicationLog.Status.SUCCESS,
                field("phase", "end"));
    }
}
