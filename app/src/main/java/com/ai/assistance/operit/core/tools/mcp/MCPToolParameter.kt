package com.ai.assistance.operit.core.tools.mcp

import kotlinx.serialization.Serializable
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Represents a parameter for an MCP tool */
@Serializable
data class MCPToolParameter(
        val name: String,
        val type: String,
        val description: String,
        val required: Boolean = false,
        val defaultValue: String? = null
) {
    /**
     * 尝试根据参数类型自动转换字符串值
     *
     * @param value 输入值（通常是字符串）
     * @return 经过类型转换的值
     */
    fun convertParameterValue(value: Any): Any {
        return when (type.lowercase()) {
            "string", "boolean", "integer", "number", "float", "double", "array", "object" -> smartConvert(value, type)
            else -> value
        }
    }

    companion object {
        internal fun fromSchema(value: String, property: JSONObject?): Any? {
            val type = property?.opt("type")
            if (type is String && type != "null") return smartConvert(value, type)
            val types = when (type) {
                "null" -> listOf("null")
                is JSONArray -> (0 until type.length()).map { type.opt(it) as? String }
                else -> {
                    val alternatives = property?.optJSONArray("anyOf") ?: property?.optJSONArray("oneOf")
                    alternatives?.let { array ->
                        (0 until array.length()).map { array.optJSONObject(it)?.opt("type") as? String }
                    }.orEmpty()
                }
            }
            // The host supplies text. If the schema accepts a string, keep it exact;
            // a quoted identifier and a boolean-looking string are both legitimate.
            if (null !in types && "string" in types) return value
            if ("null" in types && value.trim() == "null") return null
            if (types == listOf("null")) throw IllegalArgumentException("expected null")
            return smartConvert(value, types.filterNot { it == "null" }.distinct().singleOrNull())
        }

        /**
         * 尝试智能转换参数类型（无需MCPToolParameter实例）
         *
         * @param value 输入值（通常是字符串）
         * @param typeName 类型名称
         * @return 转换后的值
         */
        fun smartConvert(value: Any, typeName: String?): Any {
            if (value !is String) return value

            return when (typeName?.lowercase()) {
                "string" -> value
                "boolean" -> value.trim().lowercase().toBooleanStrictOrNull()
                    ?: throw IllegalArgumentException("expected true or false")
                "integer" -> value.trim().let { it.toIntOrNull() ?: it.toLongOrNull() }
                    ?: throw IllegalArgumentException("expected a signed 64-bit integer")
                "number" -> value.trim().let { it.toLongOrNull() ?: finiteDouble(it) }
                "float", "double" -> finiteDouble(value.trim())
                "array" -> {
                    // 尝试解析数组
                    parseArray(value)
                }
                "object" -> {
                    // 尝试解析对象
                    parseObject(value)
                }
                else -> {
                    // 如果未指定类型，尝试智能猜测
                    when {
                        // 检测是否为对象格式（JSON对象）
                        value.trimStart().startsWith("{") && value.trimEnd().endsWith("}") -> {
                            parseObject(value)
                        }
                        // 检测是否为数组格式（JSON数组或逗号分隔）
                        value.trimStart().startsWith("[") && value.trimEnd().endsWith("]") -> {
                            parseArray(value)
                        }
                        value.matches(Regex("-?\\d+(\\.\\d+)?")) -> {
                            try {
                                if (value.contains(".")) value.toDouble() else value.toLong()
                            } catch (e: Exception) {
                                value
                            }
                        }
                        value.lowercase() == "true" || value.lowercase() == "false" -> {
                            value.lowercase() == "true"
                        }
                        else -> value
                    }
                }
            }
        }

        /**
         * 解析数组字符串，支持 JSON 格式和简单格式
         * 递归处理数组内的元素
         *
         * @param value 字符串值
         * @return 解析后的列表，如果无法解析则返回原始字符串
         */
        private fun parseArray(value: String): Any {
            val trimmed = value.trim()
            
            // 尝试作为 JSON 数组解析
            try {
                val array = JSONArray(trimmed)
                return List(array.length()) { jsonValue(array.get(it)) }
            } catch (e: JSONException) {
                // JSON 解析失败，尝试修复常见的非标准格式
                if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                    try {
                        // 尝试修复格式：将逗号分隔的无引号标识符转换为带引号的 JSON 数组
                        val content = trimmed.substring(1, trimmed.length - 1).trim()
                        
                        // 检查是否是简单的标识符列表（只包含字母、数字、下划线和逗号）
                        if (content.matches(Regex("[\\w\\s,_-]+"))) {
                            // 分割元素并添加引号
                            val elements = content.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                            
                            // 如果元素看起来像标识符（非数字），则保留为字符串
                            return elements.map { element -> 
                                if (element.matches(Regex("\\d+"))) {
                                    element.toLongOrNull() ?: element
                                } else if (element.matches(Regex("\\d+\\.\\d+"))) {
                                    element.toDoubleOrNull() ?: element
                                } else {
                                    element // 保留为字符串
                                }
                            }
                        }
                        
                        // 否则，尝试一般的逗号分隔解析
                        val elements = content.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                        return elements.map { element -> smartConvert(element, null) }
                    } catch (ex: Exception) {
                        // 修复失败，返回原始值
                        return value
                    }
                }
                
                // 无法解析，返回原始值
                return value
            } catch (e: Exception) {
                return value
            }
        }
        
        /**
         * 解析对象字符串，支持 JSON 格式
         * 递归处理对象内的值
         *
         * @param value 字符串值
         * @return 解析后的 Map，如果无法解析则返回原始字符串
         */
        private fun parseObject(value: String): Any {
            val trimmed = value.trim()
            
            try {
                return objectValues(JSONObject(trimmed))
            } catch (e: JSONException) {
                // JSON 解析失败，返回原始值
                return value
            } catch (e: Exception) {
                return value
            }
        }
        private fun finiteDouble(value: String): Double = value.toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: throw IllegalArgumentException("expected a finite number")

        // Parsed JSON already carries its types. In particular quoted IDs and explicit
        // null array positions must survive both the stdio and HTTP serializers.
        private fun jsonValue(value: Any): Any? = when (value) {
            JSONObject.NULL -> null
            is JSONArray -> List(value.length()) { jsonValue(value.get(it)) }
            is JSONObject -> objectValues(value)
            else -> value
        }

        private fun objectValues(value: JSONObject): Map<String, Any?> =
            value.keys().asSequence().associateWith { jsonValue(value.get(it)) }

    }
}
