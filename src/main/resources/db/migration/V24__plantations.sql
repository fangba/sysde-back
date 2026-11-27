-- ============================================================================
-- V24 — Plantations dans SysDE (schéma plantation)
-- ============================================================================
-- Avant : les plantations venaient d'une base externe, SysDE n'en gardait que la référence (texte, sans clé étrangère)
-- et l'affectation à une section (referentiel.affectation_plantation).
-- Maintenant : SysDE porte lui-même les plantations. La table ne garde que ce qui est SAISI ; tout ce qui se déduit
-- (noms de secteur, lot et section, statut géographique, stade, superficie) est lu par la vue plantation.v_plantation.
--
-- * plantation.plantation : une plantation par ligne, rattachée à un lot (clé étrangère) et, au plus, à une section
--   de ce lot. Suppression logique (supprime_le), comme le reste de SysDE.
-- * Les références des autres tables (ligne de planning, réalisation) deviennent de vraies clés étrangères :
--   plantation_ref (texte) -> plantation_id (uuid). Les valeurs de développement sont effacées avant cette migration
--   (docker/dev-reinitialiser.sql) : les anciens codes de la base externe n'ont plus de sens.
-- * Une plantation détruite (annee_destruction atteinte) ne peut plus être choisie pour une visite.
-- * referentiel.affectation_plantation disparaît : la section d'une plantation est plantation.section_id
--   (l'historique des changements reste dans l'audit).
-- ============================================================================

CREATE SCHEMA IF NOT EXISTS plantation;
GRANT USAGE ON SCHEMA plantation TO sysde_app;
-- Pas de DELETE : une plantation ne se supprime jamais physiquement.
ALTER DEFAULT PRIVILEGES IN SCHEMA plantation GRANT SELECT, INSERT, UPDATE ON TABLES TO sysde_app;

-- ---------------------------------------------------------------------------
-- La table
-- ---------------------------------------------------------------------------
CREATE TABLE plantation.plantation (
    id_plantation          uuid         PRIMARY KEY DEFAULT util.uuid_v7(),
    num_nat_plantation     varchar(50),                      -- numéro national de la plantation
    nom_plantation         varchar(200) NOT NULL,
    code_plantation        varchar(50),                      -- code donné par l'opérateur
    operateur_id           uuid         NOT NULL REFERENCES referentiel.operateur (id),   -- émetteur du code_plantation
    -- planteur (une seule table : un planteur de plusieurs plantations est saisi sur chacune)
    num_nat_planteur       varchar(50),
    code_planteur          varchar(50),                      -- code donné par l'opérateur
    nom_planteur           varchar(200),
    contact_planteur       varchar(50),                      -- sensible : jamais dans les listes ni la carte
    num_piece_planteur     varchar(50),                      -- sensible : jamais dans les listes ni la carte
    type_piece_planteur    varchar(30)
        CHECK (type_piece_planteur IN ('CNI', 'CARTE_CONSULAIRE', 'PASSEPORT', 'EXTRAIT_NAISSANCE')),
    -- territoire : le lot est la vérité du rattachement ; la section doit être du même lot
    lot_id                 uuid         NOT NULL REFERENCES referentiel.lot (id),
    section_id             uuid,
    -- géographie
    code_geo               varchar(50),                      -- code de géoréférencement
    geom                   geometry(MultiPolygon, 4326)
        CHECK (geom IS NULL OR ST_IsValid(geom)),
    superficie_declaree_ha numeric(10,2) CHECK (superficie_declaree_ha >= 0),
    -- culture
    village                varchar(150),
    clone                  varchar(50),
    annee_planting         integer      CHECK (annee_planting BETWEEN 1900 AND 2100),
    annee_saignee          integer      CHECK (annee_saignee BETWEEN 1900 AND 2100),
    annee_destruction      integer      CHECK (annee_destruction BETWEEN 1900 AND 2100),
    cree_le                timestamptz  NOT NULL DEFAULT now(),
    cree_par               uuid,
    modifie_le             timestamptz  NOT NULL DEFAULT now(),
    modifie_par            uuid,
    supprime_le            timestamptz,
    supprime_par           uuid,
    version                bigint       NOT NULL DEFAULT 0,
    FOREIGN KEY (section_id, lot_id) REFERENCES referentiel.section (id, lot_id),
    CONSTRAINT ck_plantation_saignee_apres_planting
        CHECK (annee_saignee IS NULL OR annee_planting IS NULL OR annee_saignee >= annee_planting),
    CONSTRAINT ck_plantation_destruction_apres_planting
        CHECK (annee_destruction IS NULL OR annee_planting IS NULL OR annee_destruction >= annee_planting),
    CONSTRAINT ck_plantation_destruction_apres_saignee
        CHECK (annee_destruction IS NULL OR annee_saignee IS NULL OR annee_destruction >= annee_saignee)
);

CREATE UNIQUE INDEX ux_plantation_num_nat ON plantation.plantation (num_nat_plantation)
    WHERE supprime_le IS NULL AND num_nat_plantation IS NOT NULL;
CREATE UNIQUE INDEX ux_plantation_code_operateur ON plantation.plantation (operateur_id, code_plantation)
    WHERE supprime_le IS NULL AND code_plantation IS NOT NULL;
CREATE UNIQUE INDEX ux_plantation_code_geo ON plantation.plantation (code_geo)
    WHERE supprime_le IS NULL AND code_geo IS NOT NULL;
CREATE INDEX ix_plantation_lot ON plantation.plantation (lot_id) WHERE supprime_le IS NULL;
CREATE INDEX ix_plantation_section ON plantation.plantation (section_id) WHERE supprime_le IS NULL AND section_id IS NOT NULL;
CREATE INDEX ix_plantation_geom ON plantation.plantation USING gist (geom);

SELECT util.attacher_horodatage('plantation.plantation');

-- Années plausibles : pas plus loin que l'année prochaine (la borne dépend de la date, donc pas dans un CHECK).
CREATE FUNCTION plantation.verifier_plantation() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
  v_limite integer := extract(year FROM current_date)::integer + 1;
BEGIN
  IF NEW.annee_planting > v_limite OR NEW.annee_saignee > v_limite OR NEW.annee_destruction > v_limite THEN
    RAISE EXCEPTION 'Une année de plantation, de saignée ou de destruction ne peut pas dépasser %.', v_limite
      USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER trg_plantation_verifier BEFORE INSERT OR UPDATE ON plantation.plantation
    FOR EACH ROW WHEN (NEW.supprime_le IS NULL) EXECUTE FUNCTION plantation.verifier_plantation();

-- ---------------------------------------------------------------------------
-- Audit. Le numéro de pièce, le contact et le contour sont tracés « modifié », sans leur valeur.
-- La fonction générique retrouve l'objet par id, cle ou profil:permission ; la clé de cette table est id_plantation.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION audit.enregistrer() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, public AS $$
DECLARE
  -- Colonnes techniques ou à fort volume ignorées : les connexions ont leur propre trace (tracer_connexion).
  v_techniques text[] := ARRAY['modifie_le', 'modifie_par', 'version',
                               'derniere_connexion', 'echecs_connexion', 'verrouille_jusqu_a'];
  v_secrets    text[] := COALESCE(TG_ARGV, ARRAY[]::text[]);
  v_old        jsonb;
  v_new        jsonb;
  v_op         char(1);
  v_anciennes  jsonb;
  v_nouvelles  jsonb;
  v_objet      text;
  v_secret     text;
  v_acteur     uuid := util.acteur();
  v_utilisateur uuid;
  v_profil     char(2);
BEGIN
  IF TG_OP = 'INSERT' THEN
    v_op := 'I';
    v_new := to_jsonb(NEW) - v_secrets;
    v_nouvelles := v_new;
    v_objet := COALESCE(v_new ->> 'id', v_new ->> 'id_plantation', v_new ->> 'cle', concat_ws(':', v_new ->> 'profil', v_new ->> 'permission'));
  ELSIF TG_OP = 'DELETE' THEN
    v_op := 'D';
    v_old := to_jsonb(OLD) - v_secrets;
    v_anciennes := v_old;
    v_objet := COALESCE(v_old ->> 'id', v_old ->> 'id_plantation', v_old ->> 'cle', concat_ws(':', v_old ->> 'profil', v_old ->> 'permission'));
  ELSE
    v_old := to_jsonb(OLD) - v_secrets;
    v_new := to_jsonb(NEW) - v_secrets;
    v_objet := COALESCE(v_new ->> 'id', v_new ->> 'id_plantation', v_new ->> 'cle', concat_ws(':', v_new ->> 'profil', v_new ->> 'permission'));
    v_op := CASE WHEN (v_old ->> 'supprime_le') IS NULL AND (v_new ->> 'supprime_le') IS NOT NULL
                 THEN 'S' ELSE 'U' END;
    SELECT jsonb_object_agg(n.key, n.value), jsonb_object_agg(n.key, v_old -> n.key)
      INTO v_nouvelles, v_anciennes
      FROM jsonb_each(v_new) n
     WHERE v_old -> n.key IS DISTINCT FROM n.value
       AND n.key <> ALL (v_techniques);
    -- Un champ secret modifié est tracé sans sa valeur : on sait qu'il a changé, pas à quoi.
    FOREACH v_secret IN ARRAY v_secrets LOOP   -- sans effet si aucun secret
      IF to_jsonb(OLD) -> v_secret IS DISTINCT FROM to_jsonb(NEW) -> v_secret THEN
        v_nouvelles := COALESCE(v_nouvelles, '{}'::jsonb) || jsonb_build_object(v_secret, 'modifié');
      END IF;
    END LOOP;
    IF v_nouvelles IS NULL THEN
      RETURN NULL;                         -- seules des colonnes techniques ont changé
    END IF;
  END IF;

  IF v_acteur IS NOT NULL THEN
    SELECT c.utilisateur_id, iam.profil_a(c.id, clock_timestamp()) INTO v_utilisateur, v_profil
      FROM iam.compte c WHERE c.id = v_acteur;
  END IF;

  INSERT INTO audit.evenement
         (acteur_compte_id, acteur_utilisateur_id, acteur_profil,
          requete_id, adresse_ip, motif, schema_nom, table_nom, operation, objet_id, anciennes, nouvelles)
  VALUES (v_acteur, v_utilisateur, v_profil,
          nullif(current_setting('app.requete_id', true), ''),
          nullif(current_setting('app.adresse_ip', true), ''),
          nullif(current_setting('app.motif', true), ''),
          TG_TABLE_SCHEMA, TG_TABLE_NAME, v_op, v_objet, v_anciennes, v_nouvelles);
  RETURN NULL;
END $$;

CREATE TRIGGER trg_audit AFTER INSERT OR UPDATE OR DELETE ON plantation.plantation
    FOR EACH ROW EXECUTE FUNCTION audit.enregistrer('num_piece_planteur', 'contact_planteur', 'geom');

-- ---------------------------------------------------------------------------
-- La vue : ce que le back lit. Tout ce qui se déduit est calculé ici, rien n'est stocké en double.
-- Le contact et le numéro de pièce n'y figurent PAS : le back les lit sur la table, pour le détail seulement.
-- ---------------------------------------------------------------------------
CREATE VIEW plantation.v_plantation WITH (security_invoker = true) AS
SELECT p.id_plantation, p.num_nat_plantation, p.nom_plantation, p.code_plantation,
       p.operateur_id, o.acronyme AS operateur_acronyme,
       p.num_nat_planteur, p.code_planteur, p.nom_planteur, p.type_piece_planteur,
       p.lot_id, l.numero AS numero_lot,
       s.id AS secteur_id, s.code AS ref_secteur, s.nom AS nom_secteur,
       l.numero::text AS ref_lot, l.description AS nom_lot,
       p.section_id, sec.numero::text AS ref_section, sec.nom AS nom_section,
       p.code_geo, p.geom,
       CASE WHEN p.geom IS NULL THEN 'NON_GEOREFERENCEE' ELSE 'GEOREFERENCEE' END AS statut,
       CASE WHEN p.geom IS NOT NULL THEN round((ST_Area(p.geom::geography) / 10000)::numeric, 2)
            ELSE p.superficie_declaree_ha END AS superficie_ha,
       p.superficie_declaree_ha,
       p.village, p.clone, p.annee_planting, p.annee_saignee, p.annee_destruction,
       CASE WHEN p.annee_destruction <= extract(year FROM current_date) THEN 'DETRUITE'
            WHEN p.annee_saignee <= extract(year FROM current_date) THEN 'SAIGNEE'
            ELSE 'JEUNE' END AS stade,
       p.cree_le, p.modifie_le, p.version
  FROM plantation.plantation p
  JOIN referentiel.operateur o ON o.id = p.operateur_id
  JOIN referentiel.lot l ON l.id = p.lot_id
  JOIN referentiel.secteur s ON s.id = l.secteur_id
  LEFT JOIN referentiel.section sec ON sec.id = p.section_id
 WHERE p.supprime_le IS NULL;

GRANT SELECT ON plantation.v_plantation TO sysde_app;

-- ---------------------------------------------------------------------------
-- Les références du planning et des réalisations deviennent de vraies clés étrangères
-- ---------------------------------------------------------------------------
ALTER TABLE planning.ligne_planning RENAME COLUMN plantation_ref TO plantation_id;
ALTER TABLE planning.ligne_planning ALTER COLUMN plantation_id TYPE uuid USING plantation_id::uuid;
ALTER TABLE planning.ligne_planning
    ADD CONSTRAINT fk_ligne_plantation FOREIGN KEY (plantation_id) REFERENCES plantation.plantation (id_plantation);
CREATE INDEX ix_ligne_plantation ON planning.ligne_planning (plantation_id) WHERE supprime_le IS NULL AND plantation_id IS NOT NULL;

ALTER TABLE planning.realisation RENAME COLUMN plantation_ref TO plantation_id;
ALTER TABLE planning.realisation ALTER COLUMN plantation_id TYPE uuid USING plantation_id::uuid;
ALTER TABLE planning.realisation
    ADD CONSTRAINT fk_realisation_plantation FOREIGN KEY (plantation_id) REFERENCES plantation.plantation (id_plantation);
CREATE INDEX ix_realisation_plantation ON planning.realisation (plantation_id) WHERE supprime_le IS NULL AND plantation_id IS NOT NULL;

-- ---------------------------------------------------------------------------
-- Une plantation détruite ne peut pas être choisie pour une visite (ligne de planning, ou réalisation spontanée).
-- Détruite : annee_destruction <= année de la date de la visite. Les lignes existantes ne sont revérifiées que si la
-- plantation ou la date change.
-- ---------------------------------------------------------------------------
CREATE FUNCTION planning.refuser_plantation_detruite() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
  v_date    date;
  v_annee   integer;
  v_nom     text;
BEGIN
  IF TG_TABLE_NAME = 'ligne_planning' THEN
    v_date := NEW.date_debut;
  ELSE
    v_date := (NEW.debut_le AT TIME ZONE 'UTC')::date;
  END IF;
  SELECT p.annee_destruction, coalesce(p.code_plantation, p.nom_plantation) INTO v_annee, v_nom
    FROM plantation.plantation p WHERE p.id_plantation = NEW.plantation_id;
  IF v_annee IS NOT NULL AND v_annee <= extract(year FROM v_date) THEN
    RAISE EXCEPTION 'La plantation % est détruite depuis %.', v_nom, v_annee
      USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;

CREATE TRIGGER trg_ligne_plantation_detruite_i BEFORE INSERT ON planning.ligne_planning
    FOR EACH ROW WHEN (NEW.plantation_id IS NOT NULL AND NEW.supprime_le IS NULL)
    EXECUTE FUNCTION planning.refuser_plantation_detruite();
CREATE TRIGGER trg_ligne_plantation_detruite_u BEFORE UPDATE ON planning.ligne_planning
    FOR EACH ROW WHEN (NEW.plantation_id IS NOT NULL AND NEW.supprime_le IS NULL
                       AND (OLD.plantation_id IS DISTINCT FROM NEW.plantation_id OR OLD.date_debut IS DISTINCT FROM NEW.date_debut))
    EXECUTE FUNCTION planning.refuser_plantation_detruite();

CREATE TRIGGER trg_realisation_plantation_detruite_i BEFORE INSERT ON planning.realisation
    FOR EACH ROW WHEN (NEW.plantation_id IS NOT NULL AND NEW.ligne_id IS NULL AND NEW.supprime_le IS NULL)
    EXECUTE FUNCTION planning.refuser_plantation_detruite();
CREATE TRIGGER trg_realisation_plantation_detruite_u BEFORE UPDATE ON planning.realisation
    FOR EACH ROW WHEN (NEW.plantation_id IS NOT NULL AND NEW.ligne_id IS NULL AND NEW.supprime_le IS NULL
                       AND (OLD.plantation_id IS DISTINCT FROM NEW.plantation_id OR OLD.debut_le IS DISTINCT FROM NEW.debut_le))
    EXECUTE FUNCTION planning.refuser_plantation_detruite();

-- ---------------------------------------------------------------------------
-- Droit d'écriture : administrateurs et chefs secteur (ces derniers dans leur périmètre, vérifié par le back).
-- ---------------------------------------------------------------------------
INSERT INTO iam.permission (code, domaine, libelle) VALUES
  ('GERER_PLANTATION', 'TERRITOIRE', 'Créer, modifier, supprimer et importer des plantations');
INSERT INTO iam.profil_permission (profil, permission) VALUES
  ('AD', 'GERER_PLANTATION'), ('CS', 'GERER_PLANTATION');

-- ---------------------------------------------------------------------------
-- L'affectation à une section vit maintenant dans plantation.section_id
-- ---------------------------------------------------------------------------
DROP TABLE referentiel.affectation_plantation;
