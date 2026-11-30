package com.xiandou.utils.ast;

import java.util.ArrayList;
import java.util.List;

/**
 * DSL 词法分析器：把 query_string 风格的字符串切分成 Token 流。
 *
 * <p>只负责"切词"，不理解语法结构；语法解析交给 {@link DslParser}。</p>
 */
final class DslLexer {

    enum TokenType { TERM, AND, OR, NOT, LPAREN, RPAREN, EOF }

    static final class Token {
        final TokenType type;
        final String field;
        final String value;

        private Token(TokenType type, String field, String value) {
            this.type = type;
            this.field = field;
            this.value = value;
        }

        static Token term(String field, String value) {
            return new Token(TokenType.TERM, field, value);
        }

        static Token operator(TokenType type) {
            return new Token(type, null, null);
        }
    }

    static final Token EOF_TOKEN = Token.operator(TokenType.EOF);

    private final String src;
    private final int len;
    private int pos;
    /** 当前位置是否处于词边界；只有词首的 '-' 才是排除运算符，词内连字符（web-service）照常保留 */
    private boolean atTokenBoundary = true;
    private final List<Token> tokens = new ArrayList<>();

    DslLexer(String src) {
        this.src = src;
        this.len = src.length();
    }

    List<Token> tokenize() {
        while (pos < len) {
            char c = src.charAt(pos);
            if (Character.isWhitespace(c)) {
                pos++;
                atTokenBoundary = true;
            } else if (c == '(') {
                pos++;
                tokens.add(Token.operator(TokenType.LPAREN));
                atTokenBoundary = true;
            } else if (c == ')') {
                pos++;
                tokens.add(Token.operator(TokenType.RPAREN));
                atTokenBoundary = true;
            } else if (c == '&' && pos + 1 < len && src.charAt(pos + 1) == '&') {
                pos += 2;
                tokens.add(Token.operator(TokenType.AND));
                atTokenBoundary = true;
            } else if (c == '|' && pos + 1 < len && src.charAt(pos + 1) == '|') {
                pos += 2;
                tokens.add(Token.operator(TokenType.OR));
                atTokenBoundary = true;
            } else if (c == '!' || (c == '-' && atTokenBoundary)) {
                // ES/Lucene：- 前缀与 NOT 等价；只在词首识别，web-service 等词内连字符照常保留
                pos++;
                tokens.add(Token.operator(TokenType.NOT));
                atTokenBoundary = true;
            } else if (c == '"') {
                tokens.add(Token.term(null, readQuoted()));
                atTokenBoundary = false;
            } else {
                readBareToken();
            }
        }
        tokens.add(EOF_TOKEN);
        return tokens;
    }

    /** 读取 field:value 或裸词条；遇到引号时把引号内内容作为值 */
    private void readBareToken() {
        StringBuilder word = new StringBuilder();
        while (pos < len) {
            char c = src.charAt(pos);
            if (Character.isWhitespace(c) || c == '(' || c == ')' || c == '"') {
                break;
            }
            if (c == ':') {
                String field = word.toString();
                pos++;
                String value = pos < len && src.charAt(pos) == '"'
                        ? readQuoted()
                        : readValueChars();
                tokens.add(Token.term(field.isEmpty() ? null : field, value));
                atTokenBoundary = false;
                return;
            }
            word.append(c);
            pos++;
        }
        if (word.length() == 0) {
            // 防呆：任何未识别字符都要推进，避免死循环
            pos++;
            return;
        }
        String raw = word.toString();
        if ("AND".equals(raw)) {
            tokens.add(Token.operator(TokenType.AND));
        } else if ("OR".equals(raw)) {
            tokens.add(Token.operator(TokenType.OR));
        } else if ("NOT".equals(raw)) {
            tokens.add(Token.operator(TokenType.NOT));
        } else {
            tokens.add(Token.term(null, raw));
            atTokenBoundary = false;
            return;
        }
        // AND / OR / NOT 关键字之后仍是一个新子句的起点
        atTokenBoundary = true;
    }

    /** 读取未加引号的值，允许值中出现 ':'（如时间戳、URL） */
    private String readValueChars() {
        int start = pos;
        while (pos < len) {
            char c = src.charAt(pos);
            if (Character.isWhitespace(c) || c == '(' || c == ')' || c == '"') {
                break;
            }
            pos++;
        }
        return src.substring(start, pos);
    }

    /** 读取双引号内的文本，支持 \" 和 \\ 转义 */
    private String readQuoted() {
        pos++;
        StringBuilder sb = new StringBuilder();
        while (pos < len) {
            char c = src.charAt(pos++);
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\' && pos < len) {
                char next = src.charAt(pos++);
                if (next == '"' || next == '\\') {
                    sb.append(next);
                } else {
                    sb.append('\\').append(next);
                }
            } else {
                sb.append(c);
            }
        }
        throw new IllegalArgumentException("未闭合的引号");
    }
}
