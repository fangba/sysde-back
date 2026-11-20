-- ============================================================================
-- V22 — Photos des réalisations (envoyées par le mobile, stockées hors base : EXI-08)
-- ============================================================================
-- Le fichier est dans le stockage d'objets (StockageObjets) ; la base ne garde que sa fiche : de quoi le retrouver, vérifier
-- qu'un renvoi est identique (empreinte SHA-256) et dater la prise de vue (TRA-05 : date réelle, saisie hors ligne).
-- L'identifiant est celui de l'appareil (UUID v7) : renvoyer la même photo ne la crée pas deux fois.
-- Pas d'audit : volumétrie élevée (5 photos par activité), comme pour les réalisations ; la fiche porte sa date de réception.
CREATE TABLE planning.photo_realisation (
    id             uuid        PRIMARY KEY DEFAULT util.uuid_v7(),   -- choisi par l'appareil
    realisation_id uuid        NOT NULL REFERENCES planning.realisation (id),
    type_contenu   varchar(20) NOT NULL CHECK (type_contenu IN ('image/jpeg', 'image/png')),
    taille_octets  integer     NOT NULL CHECK (taille_octets > 0),
    empreinte      char(64)    NOT NULL,
    cle_stockage   varchar(300) NOT NULL,
    prise_le       timestamptz,                                       -- date réelle de la prise de vue, si l'appareil la donne
    recue_le       timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ix_photo_realisation ON planning.photo_realisation (realisation_id);

-- Limites, modifiables sans migration. 5 photos de 1,5 Mo par activité est la référence de dimensionnement (EXI-08).
INSERT INTO util.parametre (cle, valeur, description) VALUES
  ('photo.max_par_realisation', '5', 'Nombre maximal de photos par réalisation'),
  ('photo.taille_max_octets', '8388608', 'Taille maximale d''une photo, en octets (8 Mio ; les photos de téléphone font environ 1,5 Mio)');

-- Au plus N photos par réalisation. Le verrou sur la réalisation fait attendre un second envoi simultané : le décompte
-- ne peut pas être dépassé par deux photos qui arrivent en même temps.
CREATE FUNCTION planning.verifier_photo() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
  v_max integer;
  v_nb  integer;
BEGIN
  PERFORM 1 FROM planning.realisation WHERE id = NEW.realisation_id FOR UPDATE;
  SELECT valeur::integer INTO v_max FROM util.parametre WHERE cle = 'photo.max_par_realisation' AND supprime_le IS NULL;
  v_max := coalesce(v_max, 5);
  SELECT count(*) INTO v_nb FROM planning.photo_realisation WHERE realisation_id = NEW.realisation_id;
  IF v_nb >= v_max THEN
    RAISE EXCEPTION 'Une réalisation accepte au plus % photos.', v_max USING ERRCODE = 'check_violation';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER trg_photo_verifier BEFORE INSERT ON planning.photo_realisation
    FOR EACH ROW EXECUTE FUNCTION planning.verifier_photo();
