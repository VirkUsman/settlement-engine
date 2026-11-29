package dev.virkusman.settlement;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

@Converter
public class SideConverter implements AttributeConverter<Side, String> {
    @Override
    public String convertToDatabaseColumn(Side side) {
        return side == null ? null : side.code();
    }

    @Override
    public Side convertToEntityAttribute(String code) {
        return code == null ? null : Side.fromCode(code);
    }
}
