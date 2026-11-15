package me.snowmii.lumina.debug;

import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import me.snowmii.lumina.Lumina;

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
