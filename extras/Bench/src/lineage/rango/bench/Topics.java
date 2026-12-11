package lineage.rango.bench;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The reader's subjects. Each topic has keywords (tagging, filters, works without the TPU) and a
 * seed sentence: its embedding is what "relevant" means before the reader has saved anything,
 * and broad sources (Hacker News, arXiv, conference talks, magazines) are filtered against it.
 */
final class Topics {
    static final class Topic {
        final String key, label, seed;
        final Pattern words;
        Topic(String key, String label, String words, String seed) {
            this.key = key; this.label = label; this.seed = seed;
            this.words = Pattern.compile("\\b(?:" + words + ")", Pattern.CASE_INSENSITIVE);
        }
    }

    static final Topic[] ALL = {
        new Topic("embedded", "Embedded",
            "microcontroller|mcu\\b|firmware|rtos|zephyr|freertos|nuttx|embedded|stm32|esp32|nrf5|rp2040|rp2350|cortex-m|bare.?metal|bootloader|u-boot|yocto|buildroot|device.?tree|jtag|swd\\b|interrupt|dma\\b|low.?power|tinyml",
            "Embedded firmware on microcontrollers and embedded Linux: RTOS, bare-metal drivers, interrupts, DMA, boot, low-power design and fitting software into tight hardware."),
        new Topic("iot", "IoT",
            "iot\\b|internet of things|lorawan|lora\\b|zigbee|matter\\b|thread\\b|ble\\b|bluetooth low energy|mqtt|sensor network|edge device|edge computing|smart home|ota update|esp-now|nb-iot|lte-m",
            "Internet of Things devices and networks: LoRa, BLE, Zigbee, Matter, MQTT, battery-powered sensor nodes, edge computing and device fleets."),
        new Topic("industrial", "Industrial",
            "plc\\b|plcs\\b|scada|\\bics\\b|\\bot\\b security|operational technology|modbus|profinet|profibus|ethercat|opc.?ua|\\bhmi\\b|industrial|automation|ladder logic|iec.?61131|iec.?62443|\\bdcs\\b|robot|cnc\\b|motion control|fieldbus|historian|stuxnet",
            "Industrial automation and control systems: PLCs, SCADA, fieldbus and OPC UA, motion control, robotics, and the security of operational technology."),
        new Topic("rf", "RF & signals",
            "\\bsdr\\b|software.?defined radio|radio|\\brf\\b|antenna|\\bdsp\\b|signal processing|spectrum|satellite|gnss|\\bgps\\b|radar|modulat|demodulat|sigint|\\bham\\b|amateur radio|rtl-sdr|hackrf|gnu radio|baseband|beamform|\\bfft\\b|filter design|wireless|5g\\b|lte\\b|wi-?fi|cubesat|direction finding",
            "Software-defined radio, digital signal processing, RF engineering, satellites and radar, and signals intelligence: capturing, decoding and analysing radio signals."),
        new Topic("infra", "Infrastructure",
            "data.?cent(?:er|re)|cloud|kubernetes|distributed|storage|network|latency|throughput|kernel|linux|scheduler|performance|server|\\bhpc\\b|cluster|database|io_uring|ebpf|rdma|virtuali[sz]|hypervisor|\\btcp\\b|load balanc|observability|power usage",
            "Computing infrastructure: data centres, servers, distributed systems, networking, storage, operating-system kernels and performance engineering at scale."),
        new Topic("silicon", "Silicon",
            "\\bcpu|\\bgpu|\\bnpu|\\btpu|asic|chip|silicon|semiconductor|processor|microarchitecture|risc-?v|\\barm\\b|x86|dram|\\bhbm\\b|pcie|\\bcxl\\b|accelerator|transistor|\\bdie\\b|wafer|tsmc|fpga|verilog|vhdl|cache|simd|vector unit|memory bandwidth",
            "Processors and hardware design: CPU and GPU microarchitecture, accelerators and NPUs, memory systems, FPGAs, chip design, and how software uses caches, SIMD and memory bandwidth."),
    };

    /** the cross-cutting interest, also a seed: software that fits its hardware */
    static final String CORE_SEED = "How software is designed and optimized for the hardware it runs on: "
            + "mapping algorithms onto processors, memory hierarchies, accelerators, radios and real-time constraints.";

    private Topics() { }

    static Topic byKey(String k) {
        for (Topic t : ALL) if (t.key.equals(k)) return t;
        return null;
    }

    /** topic keys by keywords in title + summary, plus the source's own hints */
    static String tag(String title, String summary, String hints) {
        String text = (title + " " + summary).toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (Topic t : ALL) {
            boolean hinted = hints != null && ("," + hints + ",").contains("," + t.key + ",");
            if (hinted || t.words.matcher(text).find()) out.add(t.key);
        }
        return String.join(",", out);
    }
}
