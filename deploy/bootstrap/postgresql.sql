-- 僅在新建空白實例資料庫交易中執行。相容共用查詢，保留原始 JSON 文字。
CREATE FUNCTION unixepoch() RETURNS bigint LANGUAGE sql STABLE AS
$$ SELECT floor(extract(epoch from now()))::bigint $$;
CREATE FUNCTION unixepoch(text,text) RETURNS bigint LANGUAGE sql STABLE AS
$$ SELECT floor(extract(epoch from date_trunc('day',now() at time zone 'UTC')))::bigint $$;
CREATE FUNCTION instr(text,text) RETURNS int LANGUAGE sql IMMUTABLE AS $$ SELECT strpos($1,$2) $$;
CREATE FUNCTION julianday(text) RETURNS double precision LANGUAGE sql STABLE AS
$$ SELECT extract(epoch from $1::timestamptz)/86400.0+2440587.5 $$;
CREATE FUNCTION json_valid(text) RETURNS boolean LANGUAGE plpgsql IMMUTABLE AS $$
BEGIN
 PERFORM $1::jsonb;
 RETURN $1 IS NOT NULL;
EXCEPTION WHEN data_exception THEN RETURN false;
END $$;
CREATE FUNCTION json_extract(text,text) RETURNS text LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE v jsonb;
BEGIN
 v := $1::jsonb #> string_to_array(substr($2,3),'.');
 IF jsonb_typeof(v)='boolean' THEN RETURN (v::boolean)::integer::text; END IF;
 RETURN v #>> '{}';
EXCEPTION WHEN data_exception THEN RETURN NULL;
END $$;
CREATE FUNCTION json_each(text,text) RETURNS TABLE(key text,value text) LANGUAGE plpgsql IMMUTABLE AS $$
DECLARE v jsonb;
BEGIN
 v := $1::jsonb #> string_to_array(substr($2,3),'.');
 IF jsonb_typeof(v)='object' THEN RETURN QUERY SELECT * FROM jsonb_each_text(v);
 ELSIF jsonb_typeof(v)='array' THEN RETURN QUERY SELECT (ordinality-1)::text,x FROM jsonb_array_elements_text(v) WITH ORDINALITY a(x,ordinality);
 END IF;
END $$;
CREATE FUNCTION concat_item(text,text) RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $$ SELECT $1||','||$2 $$;
CREATE AGGREGATE group_concat(text) (sfunc=concat_item,stype=text);

CREATE FUNCTION json_remove(text,text) RETURNS text LANGUAGE sql IMMUTABLE AS
$$ SELECT ($1::jsonb #- string_to_array(substr($2,3),'.'))::text $$;
CREATE FUNCTION json_remove(text,text,text) RETURNS text LANGUAGE sql IMMUTABLE AS
$$ SELECT json_remove(json_remove($1,$2),$3) $$;
