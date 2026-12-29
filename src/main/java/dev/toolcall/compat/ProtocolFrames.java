package dev.toolcall.compat;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.toolcall.compat.ToolCallStream.Call;

import java.util.List;

/** 各协议自行识别终态，统一入口负责生命周期和派发前的交叉检查。 */
interface ProtocolFrames {
    void accept(ObjectNode event);
    void onDoneMarker();
    boolean complete();
    ObjectNode finish();
    void normalize(ObjectNode response, List<Call> calls, boolean streamed);
}
