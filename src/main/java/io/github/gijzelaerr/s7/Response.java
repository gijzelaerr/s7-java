package io.github.gijzelaerr.s7;

/**
 * A parsed S7 reply PDU (ACK, ACK_DATA or USER_DATA), as python-snap7's {@code S7Protocol.parse_response} returns it.
 * Sections the PDU does not carry are {@code null}.
 */
public final class Response {
    /** The PDU reference. */
    public final int sequence;
    public final int paramLength;
    public final int dataLength;
    /** The header error word (class and code); always 0 here, since a nonzero word is raised. */
    public final int errorCode;
    /** The parameter section as sent, or {@code null}. */
    public final byte[] rawParameters;
    /** The data section as sent, or {@code null}. */
    public final byte[] rawData;
    /** The decoded parameter section, or {@code null}. */
    public final Parameters parameters;
    /** The decoded data section, or {@code null}. */
    public final DataInfo data;

    Response(int sequence, int paramLength, int dataLength, int errorCode, byte[] rawParameters, byte[] rawData,
            Parameters parameters, DataInfo data) {
        this.sequence = sequence;
        this.paramLength = paramLength;
        this.dataLength = dataLength;
        this.errorCode = errorCode;
        this.rawParameters = rawParameters;
        this.rawData = rawData;
        this.parameters = parameters;
        this.data = data;
    }

    /** A response that holds only a data payload (the client's view of reassembled USER_DATA fragments). */
    static Response ofPayload(byte[] payload) {
        return new Response(0, 0, payload.length, 0, null, payload, null,
                new DataInfo(0xFF, 0x09, payload.length, payload, null));
    }

    /** The data payload, or an empty array. */
    public byte[] payload() {
        return data != null && data.data != null ? data.data : new byte[0];
    }

    /**
     * The parameter section. Fields that the PDU does not carry are {@code null}; USER_DATA replies fill only the
     * USER_DATA fields.
     */
    public static final class Parameters {
        public final Integer functionCode;
        public final Integer itemCount;
        public final Integer maxAmqCaller;
        public final Integer maxAmqCallee;
        public final Integer pduLength;
        public final boolean userData;
        public final int group;
        public final int subfunction;
        public final int sequenceNumber;
        public final int dataUnitReference;
        public final int lastDataUnit;
        public final int userDataErrorCode;

        private Parameters(Integer functionCode, Integer itemCount, Integer maxAmqCaller, Integer maxAmqCallee,
                Integer pduLength, boolean userData, int group, int subfunction, int sequenceNumber,
                int dataUnitReference, int lastDataUnit, int userDataErrorCode) {
            this.functionCode = functionCode;
            this.itemCount = itemCount;
            this.maxAmqCaller = maxAmqCaller;
            this.maxAmqCallee = maxAmqCallee;
            this.pduLength = pduLength;
            this.userData = userData;
            this.group = group;
            this.subfunction = subfunction;
            this.sequenceNumber = sequenceNumber;
            this.dataUnitReference = dataUnitReference;
            this.lastDataUnit = lastDataUnit;
            this.userDataErrorCode = userDataErrorCode;
        }

        static Parameters empty() {
            return new Parameters(null, null, null, null, null, false, 0, 0, 0, 0, 0, 0);
        }

        static Parameters function(int functionCode, Integer itemCount) {
            return new Parameters(functionCode, itemCount, null, null, null, false, 0, 0, 0, 0, 0, 0);
        }

        static Parameters setup(int functionCode, int caller, int callee, int pduLength) {
            return new Parameters(functionCode, null, caller, callee, pduLength, false, 0, 0, 0, 0, 0, 0);
        }

        static Parameters userData(int group, int subfunction, int sequenceNumber, int dataUnitReference,
                int lastDataUnit, int errorCode) {
            return new Parameters(null, null, null, null, null, true, group, subfunction, sequenceNumber,
                    dataUnitReference, lastDataUnit, errorCode);
        }
    }

    /**
     * The data section. A one-byte section is a bare return code; a section of four or more bytes has a return code,
     * transport size, length and the data; a two- or three-byte section is kept only as {@link #raw}.
     */
    public static final class DataInfo {
        public final Integer returnCode;
        public final Integer transportSize;
        public final Integer dataLength;
        public final byte[] data;
        public final byte[] raw;

        DataInfo(Integer returnCode, Integer transportSize, Integer dataLength, byte[] data, byte[] raw) {
            this.returnCode = returnCode;
            this.transportSize = transportSize;
            this.dataLength = dataLength;
            this.data = data;
            this.raw = raw;
        }

        /** The return code, or 0xFF when the section has none (python-snap7's default). */
        public int returnCodeOr(int fallback) {
            return returnCode != null ? returnCode : fallback;
        }
    }
}
