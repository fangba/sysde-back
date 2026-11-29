-- ============================================================================
-- V26 — Rapports de visite de plantation (saisis et mis en PDF sur la tablette)
-- ============================================================================
-- La tablette envoie d'abord les données saisies, puis le PDF qu'elle en a tiré (les signatures sont dedans).
-- * Une correction après clôture est une NOUVELLE VERSION, sous le même numéro : les précédentes sont gardées.
-- * Le serveur n'écrit qu'une fois une version ; seul le PDF est ajouté ensuite (pas de suppression).
-- * Le fichier va dans le stockage d'objets (StockageObjets) ; la base garde sa fiche et son empreinte.
-- Pas d'audit, comme les réalisations et les photos : la fiche porte ses dates de réception.
CREATE TABLE planning.rapport_visite (
    id             uuid         PRIMARY KEY DEFAULT util.uuid_v7(),
    realisation_id uuid         NOT NULL REFERENCES planning.realisation (id),
    version        integer      NOT NULL CHECK (version >= 1),
    numero         varchar(60)  NOT NULL,                  -- créé par la tablette
    modele         varchar(40)  NOT NULL CHECK (modele IN ('VISITE_PLANTATION')),
    modele_version integer      NOT NULL CHECK (modele_version >= 1),
    donnees        jsonb        NOT NULL,
    empreinte      char(64)     NOT NULL,                  -- du contenu envoyé : un renvoi identique est sans effet
    etabli_le      timestamptz  NOT NULL,                  -- clôture sur l'appareil
    recu_le        timestamptz  NOT NULL DEFAULT now(),
    pdf_cle        varchar(300),
    pdf_empreinte  char(64),
    pdf_taille     integer      CHECK (pdf_taille > 0),
    pdf_recu_le    timestamptz,
    CONSTRAINT ux_rapport_visite_version UNIQUE (realisation_id, version),
    CONSTRAINT ck_rapport_visite_pdf CHECK (num_nulls(pdf_cle, pdf_empreinte, pdf_taille, pdf_recu_le) IN (0, 4))
);
CREATE INDEX ix_rapport_visite_numero ON planning.rapport_visite (numero);

INSERT INTO util.parametre (cle, valeur, description) VALUES
  ('rapport.taille_max_octets', '2097152', 'Taille maximale du PDF d''un rapport de visite, en octets (2 Mio)');
