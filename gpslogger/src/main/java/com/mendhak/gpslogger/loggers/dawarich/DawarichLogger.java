package com.mendhak.gpslogger.loggers.dawarich;

import android.location.Location;
import com.mendhak.gpslogger.common.*;
import com.mendhak.gpslogger.common.slf4j.Logs;
import com.mendhak.gpslogger.loggers.FileLogger;
import com.mendhak.gpslogger.senders.dawarich.DawarichManager;

public class DawarichLogger implements FileLogger {

    private static final org.slf4j.Logger LOG = Logs.of(DawarichLogger.class);

    private final SerializableFIFOBuffer<SerializableLocation> buffer;

    public DawarichLogger (String persistenceFilePath) {
        this.buffer = SerializableFIFOBuffer.getInstance(DawarichManager.getBufferPath(persistenceFilePath));
    }

    @Override
    public void write(Location loc) throws Exception {
        if (!Session.getInstance().hasDescription()) {
            annotate("", loc);
        }
    }

    @Override
    public void annotate(String description, Location loc) throws Exception {
        PreferenceHelper preferenceHelper = PreferenceHelper.getInstance();
        SerializableLocation sloc = new SerializableLocation(loc);

        if(!Systems.isNetworkAvailable((AppSettings.getInstance())) && preferenceHelper.shouldDawarichLoggingDiscardOfflineLocations()) return;

        BatteryInfo batteryInfo = Systems.getBatteryInfo(AppSettings.getInstance());
        sloc.setBatteryLevel(batteryInfo.BatteryLevel);
        sloc.setBatteryCharging(batteryInfo.IsCharging);
        sloc.setMotion(preferenceHelper.getDawarichMotion());
        sloc.setActivity(preferenceHelper.getDawarichActivity());

        this.buffer.push(sloc);

        if (this.buffer.getSize() >= preferenceHelper.getDawarichBatchMin()) {
            try {
                new DawarichManager(preferenceHelper).uploadQueue();
            } catch (Exception e) {
                // The location is queued, the next point or auto send will schedule the upload again.
                // Don't throw: the service would report a file write failure and skip the loggers after this one.
                LOG.error("Could not schedule the Dawarich upload", e);
            }
        }

    }

    @Override
    public String getName() {
        return "DAWARICH";
    }
}
