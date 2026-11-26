package me.snowmii.lumina.debug;

import jdk.jfr.*;

@Name("lumina.CpuFrame")
@Label("Lumina CPU frame")
@Category("Lumina")
@StackTrace(false)
public final class CpuFrameEvent extends Event {
    @Label("Pipeline frame ID")
    public long frameId;
    @Label("System.nanoTime at frame entry")
    public long nanoTime;
}
